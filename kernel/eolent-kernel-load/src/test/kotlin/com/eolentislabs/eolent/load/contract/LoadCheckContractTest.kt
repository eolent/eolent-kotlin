package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.loading.LoadErasure
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadCheck
import com.eolentislabs.eolent.load.LoadCheckRequest
import com.eolentislabs.eolent.load.LoadCheckSum
import com.eolentislabs.eolent.load.LoadCloseRequest
import com.eolentislabs.eolent.load.LoadFailedException
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadRecords
import com.eolentislabs.eolent.load.LoadRefusedException
import com.eolentislabs.eolent.load.LoadReport
import com.eolentislabs.eolent.load.LoadRequest
import com.eolentislabs.eolent.load.LoadRunnerFactory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal val CHECKED =
    """
    { "mappingVersion": "1", "source": "oldshop", "timeZone": "America/Sao_Paulo",
      "entities": [
        { "target": "Sales.Customer", "from": "clients", "key": ["id"], "fields": { "code": { "column": "code" }, "name": { "join": ["first", "last"] } } },
        { "target": "Sales.Invoice", "from": "bills", "key": ["id"],
          "fields": { "customerId": { "ref": "Sales.Customer", "column": "client_id" }, "number": { "column": "no" }, "total": { "sum": ["net", "tax"] }, "issuedOn": { "column": "issued" } } }
      ],
      "checks": [
        { "id": "Customers", "kind": "count", "table": "clients", "target": { "entity": "Sales.Customer" } },
        { "id": "Amounts billed", "kind": "sum", "table": "bills", "columns": ["net", "tax"], "target": { "entity": "Sales.Invoice", "field": "total" } },
        { "id": "Billed per month", "kind": "sum", "table": "bills", "columns": ["bills.net", "tax"], "by": "month(issued)", "target": { "entity": "Sales.Invoice", "field": "total", "by": "issuedOn" }, "expected": "3480.00" }
      ] }
    """.trimIndent()

// The mapping a hurried person writes: the tax is forgotten.
private val WRONG = CHECKED.replace("""{ "sum": ["net", "tax"] }""", """{ "column": "net" }""")

private const val VALUE = "Novakova-value-of-the-row"

@Configuration(proxyBeanMethods = false)
open class StoredBalance {
    @Bean
    open fun northBalance(): LoadCheck = LoadCheck("Stored balance") { listOf(LoadCheckSum("north", BigDecimal("10"), BigDecimal("12.5"))) }
}

@Configuration(proxyBeanMethods = false)
open class InvoicesCompared {
    @Bean
    open fun invoices(): LoadCheck = LoadCheck("Invoices", compares = listOf("Sales.Invoice")) { emptyList() }
}

@Configuration(proxyBeanMethods = false)
open class MisnamedCompared {
    @Bean
    open fun misnamed(): LoadCheck = LoadCheck("Invoices", compares = listOf("Sales.Invoices")) { emptyList() }
}

// No check names the invoices, and their total is one column as it is.
private val UNCHECKED =
    WRONG.substringBefore(
        """,
    { "id": "Amounts billed""",
    ) + " ] }"

@Configuration(proxyBeanMethods = false)
open class BrokenCheck {
    @Bean
    open fun broken(): LoadCheck = LoadCheck("Broken") { throw IllegalArgumentException("The value '$VALUE' is not allowed.") }
}

/** The checks, the report and the close (hub `spec/load.md` sections 9.5 and 12). */
@Suppress("FunctionNaming", "MaxLineLength", "LargeClass")
@ExtendWith(OutputCaptureExtension::class)
class LoadCheckContractTest : LoadHarness() {
    // A bill of the first client, which is the only one there is.
    private fun oneBill() = bills(1)[0].also { it["client_id"] = 1 }

    private fun bill(
        id: Int,
        net: Int,
        number: String = "X-$id",
        issued: String = "2024-03-05",
    ): Map<String, Any?> = mapOf("id" to id, "client_id" to 1, "no" to number, "net" to net, "issued" to issued)

    private fun person(
        id: Int,
        referrer: Int? = null,
    ): Map<String, Any?> = mapOf("id" to id, "code" to "P$id", "last" to "old-$id", "referrer" to referrer)

    private fun runner(host: Host) =
        host.context
            .getBean(LoadRunnerFactory::class.java)
            .runner()

    private fun check(
        host: Host,
        mapping: String = CHECKED,
        accepted: String? = null,
        report: Path? = folder.resolve("checked"),
    ): LoadReport =
        runner(host).check(
            LoadCheckRequest(LoadMapping.parse(mapping), FolderLoadSource(folder), TENANT_A, accepted, report, "1.2.3"),
        )

    private fun close(
        host: Host,
        mapping: String = CHECKED,
        confirm: Boolean = true,
    ) = runner(host).close(LoadCloseRequest(LoadMapping.parse(mapping), TENANT_A) { confirm })

    private fun differences(report: LoadReport): List<String> =
        report.sums
            .filter { it.difference != "0" }
            .map { "${it.check} ${it.group.orEmpty()} ${it.source} ${it.target} ${it.difference} ${it.accepted}" }

    private fun acceptance(vararg lines: Map<String, String>): String = JsonMapper().writeValueAsString(lines.toList())

    private fun ofCheck(
        check: String,
        difference: String,
        reason: String,
        group: String? = null,
    ): Map<String, String> =
        listOfNotNull("check" to check, group?.let { "group" to it }, "difference" to difference, "reason" to reason).toMap()

    private fun ofRow(
        entity: String,
        legacyId: String,
        reason: String,
        code: String? = null,
    ): Map<String, String> =
        listOfNotNull("entity" to entity, "legacyId" to legacyId, code?.let { "code" to it }, "reason" to reason).toMap()

    private fun inSystem(
        host: Host,
        work: () -> Unit,
    ) = TenantContext.inTenant(TENANT_A) {
        RecordScopes.runAsSystem { host.context.getBean(UnitOfWork::class.java).run { work() } }
    }

    @Test
    fun `a right load passes its check and the report says so in a page and in json`(output: CapturedOutput) {
        val host = host()
        write("clients", clients())
        write("bills", bills())
        run(host, mapping = CHECKED)
        val written = folder.resolve("report")

        val report = check(host, report = written)

        assertThat(report.verdict).isEqualTo("passed")
        assertThat(differences(report)).isEmpty()
        assertThat(report.sums.map { listOfNotNull(it.check, it.group, it.source, it.target).joinToString(" ") })
            .containsExactly("Customers 25 25", "Amounts billed 3487.5 3487.5", "Billed per month 2024-03 3487.5 3487.5")
        assertThat(report.counts).allSatisfy {
            assertThat(it.created + it.updated + it.unchanged + it.kept + it.merged + it.rejected + it.leftOut + it.deleted + it.erased)
                .isEqualTo(it.read)
        }
        assertThat(report.counts.map { it.read }).containsExactly(25, 30)
        // Twenty records of each, those with the smallest ids, with what they were and what they are.
        assertThat(report.samples).hasSize(40)
        val smallest =
            host
                .sql("select new_id from eolent_load_map where entity = 'Sales.Invoice'") { host.uuid(it.getObject(1)).toString() }
                .sorted()
                .take(20)
        val invoices = report.samples.filter { it.entity == "Sales.Invoice" }
        assertThat(invoices.map { it.id.toString() }).containsExactlyElementsOf(smallest)
        assertThat(invoices).allSatisfy {
            assertThat(BigDecimal(it.new["total"]))
                .isEqualByComparingTo(BigDecimal(it.old["net"]) + BigDecimal(it.old["tax"]))
        }

        val json = JsonMapper().readTree(Files.readString(written.resolve("report.json")))
        assertThat(listOf("reportVersion", "verdict", "tenantId", "applicationVersion").map { json.get(it).asString() })
            .containsExactly("1", "passed", TENANT_A.toString(), "1.2.3")
        assertThat(json.get("mappingFingerprint").asString()).hasSize(64)
        assertThat(json.get("source").get("name").asString()).isEqualTo("oldshop")
        assertThat(json.get("personalData").booleanValue()).isTrue()
        val html = Files.readString(written.resolve("report.html"))
        assertThat(html.indexOf("PASSED")).isBetween(0, html.indexOf("<table"))
        assertThat(html).contains("personal data", "Date: ____")
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(written))).isEqualTo("rwx------")
            listOf("report.html", "report.json").forEach {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(written.resolve(it)))).isEqualTo("rw-------")
            }
        }
        assertThat(output.all).doesNotContain("Novakova", "oldshop:")
    }

    @Test
    fun `a check that writes no report does not count as passed`() {
        val host = host()
        write("clients", clients())
        write("bills", bills())
        run(host, mapping = CHECKED)

        assertThat(check(host, report = null).verdict).isEqualTo("passed")
        assertThatThrownBy { close(host) }.isInstanceOf(LoadRefusedException::class.java).hasMessageContaining("no check")
    }

    @Test
    fun `a check that writes no report leaves an earlier pass if it passes and takes it away if it fails`() {
        val host = host()
        write("clients", clients())
        write("bills", bills())
        run(host, mapping = CHECKED)
        assertThat(check(host).verdict).isEqualTo("passed")

        // A failed one takes the pass away, although it wrote nothing.
        write("bills", bills().dropLast(1))
        assertThat(check(host, report = null).verdict).isEqualTo("failed")
        write("bills", bills())
        assertThatThrownBy { close(host) }.isInstanceOf(LoadRefusedException::class.java).hasMessageContaining("did not pass")

        assertThat(check(host).verdict).isEqualTo("passed")
        // A passed one records nothing: close still goes by the check before, and by its mapping.
        assertThat(check(host, "$CHECKED ", report = null).verdict).isEqualTo("passed")
        assertThatThrownBy { close(host, "$CHECKED ") }.hasMessageContaining("mapping")
        close(host)
    }

    @Test
    fun `a check that records nothing takes a pass away when it fails`() {
        val host = host()
        write("clients", clients())
        write("bills", bills())
        run(host, mapping = CHECKED)
        assertThat(check(host).verdict).isEqualTo("passed")

        write("bills", bills().dropLast(1))
        val dry = LoadCheckRequest(LoadMapping.parse(CHECKED), FolderLoadSource(folder), TENANT_A, record = false)
        assertThat(runner(host).check(dry).verdict).isEqualTo("failed")

        assertThatThrownBy { close(host) }.isInstanceOf(LoadRefusedException::class.java).hasMessageContaining("did not pass")
    }

    @Test
    fun `a moment with a space and a zone in the old database has its month`() {
        val host = host()
        write("clients", clients())
        write("bills", listOf(oneBill()))
        run(host, mapping = CHECKED)
        write("bills", listOf(oneBill().also { it["issued"] = "2024-03-05 10:00:00+02:00" }))

        val months = check(host).sums.filter { it.check == "Billed per month" }

        assertThat(months.map { it.group }).containsExactly("2024-03")
    }

    @Test
    fun `an erasure makes the next check differ, since the old row is still there`() {
        val host = host()
        write("clients", clients())
        write("bills", listOf(oneBill()))
        run(host, mapping = CHECKED)
        assertThat(check(host).verdict).isEqualTo("passed")
        val erased =
            host
                .sql("select new_id from eolent_load_map where entity = 'Sales.Customer' and legacy_id = 'oldshop:clients:4'") {
                    host.uuid(it.getObject(1))
                }.single()
        inSystem(host) { host.context.getBean(LoadErasure::class.java).forget("Sales.Customer", erased) }

        // The pass was of the data before the erasure.
        assertThatThrownBy { close(host) }.isInstanceOf(LoadRefusedException::class.java).hasMessageContaining("did not pass")

        val report = check(host)

        assertThat(report.verdict).isEqualTo("failed")
        assertThat(differences(report).filter { it.startsWith("Customers ") }).containsExactly("Customers  25 24 -1 false")
    }

    @Test
    fun `the records of a check are read page by page, without the deleted ones`() {
        val host = host()
        write("clients", clients())
        write("bills", listOf(oneBill()))
        run(host, mapping = CHECKED)
        val gone =
            host
                .sql("select new_id from eolent_load_map where entity = 'Sales.Customer' and legacy_id = 'oldshop:clients:4'") {
                    host.uuid(it.getObject(1))
                }.single()
        inSystem(host) { host.entities.remove(host.entities.find(Customer::class.java, gone)) }
        val pages = mutableListOf<List<UUID>>()

        inSystem(host) { LoadRecords(host.entities).pages(Customer::class, 5) { page -> pages += page.map { it.first } } }

        assertThat(pages.map { it.size }).containsExactly(5, 5, 5, 5, 4)
        assertThat(pages.flatten()).doesNotHaveDuplicates().doesNotContain(gone)
    }

    @Test
    fun `a record deleted in the application is not part of the new side of a check`() {
        val host = host()
        write("clients", clients())
        write("bills", listOf(oneBill()))
        run(host, mapping = CHECKED)
        val gone =
            host
                .sql("select new_id from eolent_load_map where entity = 'Sales.Customer' and legacy_id = 'oldshop:clients:4'") {
                    host.uuid(it.getObject(1))
                }.single()
        inSystem(host) { host.entities.remove(host.entities.find(Customer::class.java, gone)) }

        assertThat(differences(check(host)).filter { it.startsWith("Customers ") }).containsExactly("Customers  25 24 -1 false")
    }

    @Test
    fun `a check whose report cannot be written does not count as passed`() {
        val host = host()
        write("clients", clients())
        write("bills", bills())
        run(host, mapping = CHECKED)
        // A file where the folder of the report would be.
        val taken = folder.resolve("taken").also { Files.writeString(it, "x") }

        assertThatThrownBy { check(host, report = taken) }.isInstanceOf(Exception::class.java)
        assertThatThrownBy { close(host) }.isInstanceOf(LoadRefusedException::class.java).hasMessageContaining("did not pass")

        assertThat(check(host, report = folder.resolve("report")).verdict).isEqualTo("passed")
        close(host)
    }

    @Test
    fun `a mapping made wrong on purpose fails the check with the sum that shows it`() {
        val host = host()
        write("clients", clients())
        write("bills", bills())
        run(host, mapping = WRONG)
        val written = folder.resolve("report")

        val report = check(host, WRONG, report = written)

        assertThat(report.verdict).isEqualTo("failed")
        assertThat(differences(report)).containsExactly(
            "Amounts billed  3487.5 3480 -7.5 false",
            "Billed per month 2024-03 3487.5 3480 -7.5 false",
        )
        val html = Files.readString(written.resolve("report.html"))
        assertThat(html).contains("NOT PASSED", "<td>-7.5</td><td>0</td><td>DOES NOT AGREE</td>")
        assertThatThrownBy { close(host, WRONG) }.isInstanceOf(LoadRefusedException::class.java)

        // A person accepts it: the exact amount of each group, with a reason. Another amount accepts nothing.
        val other =
            check(
                host,
                WRONG,
                acceptance(
                    ofCheck("Amounts billed", "-7.50", "tax is no longer kept"),
                    ofCheck("Billed per month", "-7.4", "old", "2024-03"),
                ),
            )
        assertThat(other.verdict).isEqualTo("failed")
        assertThat(other.listed.single { it.code == "unused-acceptance" }.entity).isEqualTo("Billed per month")
        val accepted =
            check(
                host,
                WRONG,
                acceptance(
                    ofCheck("Amounts billed", "-7.5", "tax is no longer kept"),
                    ofCheck("Billed per month", "-7.5", "tax is no longer kept", "2024-03"),
                ),
            )
        assertThat(accepted.verdict).isEqualTo("passed")
        assertThat(accepted.listed).isEmpty()
        close(host, WRONG)
    }

    @Test
    fun `a rejected row and a conflict fail the check until each is accepted`() {
        val host = host()
        write("clients", clients(2))
        write("bills", listOf(bill(1, 10), bill(2, 20, issued = "not a date")))
        val mapping =
            """
            { "mappingVersion": "1", "source": "oldshop", "timeZone": "UTC",
              "entities": [
                { "target": "Sales.Customer", "from": "clients", "key": ["id"], "fields": { "code": { "column": "code" }, "name": { "column": "first" } } },
                { "target": "Sales.Invoice", "from": "bills", "key": ["id"],
                  "fields": { "customerId": { "ref": "Sales.Customer", "column": "client_id" }, "number": { "column": "no" }, "total": { "column": "net" }, "issuedOn": { "column": "issued", "default": "2000-01-01" } } } ] }
            """.trimIndent()
        run(host, mapping = mapping)
        inSystem(host) {
            host.entities
                .createQuery("select c from Customer c where c.code = 'C001'", Customer::class.java)
                .singleResult.name = "person"
        }
        val clients = clients(2)
        clients[0]["first"] = "Old"
        write("clients", clients)
        run(host, mapping = mapping)

        val report = check(host, mapping)

        assertThat(report.verdict).isEqualTo("failed")
        assertThat(report.rejected.single().legacyId).isEqualTo("oldshop:bills:2")
        assertThat(report.conflicts.single().legacyId).isEqualTo("oldshop:clients:1")
        val code = report.rejected.single().code
        val conflict = ofRow("Sales.Customer", "oldshop:clients:1", "ours is right")

        fun bill2(code: String?) = ofRow("Sales.Invoice", "oldshop:bills:2", "typed again by hand", code)

        // A rejected row is accepted only by a line with the code of its rejection.
        for (line in listOf(bill2(null), bill2("$code.Other"))) {
            val refused = check(host, mapping, acceptance(line, conflict))
            assertThat(refused.verdict).isEqualTo("failed")
            assertThat(refused.rejected.single().accepted).isFalse()
            assertThat(refused.listed.single { it.code == "unused-acceptance" }.legacyId).isEqualTo("oldshop:bills:2")
        }

        val accepted = check(host, mapping, acceptance(bill2(code), conflict))
        assertThat(accepted.verdict).isEqualTo("passed")
        assertThat(accepted.rejected.single().accepted).isTrue()
    }

    @Test
    fun `a close needs a passed check after the last run and a yes and a closed load needs to be reopened`() {
        val host = host()
        write("clients", clients(1))
        write("bills", listOf(oneBill()))
        assertThatThrownBy { close(host) }.isInstanceOf(LoadRefusedException::class.java)
        assertThatThrownBy { check(host) }.isInstanceOf(LoadRefusedException::class.java)
        run(host, mapping = CHECKED)
        assertThatThrownBy { close(host) }.isInstanceOf(LoadRefusedException::class.java).hasMessageContaining("no check")
        assertThat(check(host).verdict).isEqualTo("passed")
        run(host, mapping = CHECKED)
        assertThatThrownBy { close(host) }.isInstanceOf(LoadRefusedException::class.java).hasMessageContaining("no check")
        check(host)
        assertThatThrownBy { close(host, "$CHECKED ") }.isInstanceOf(LoadRefusedException::class.java).hasMessageContaining("mapping")
        assertThatThrownBy { close(host, confirm = false) }.isInstanceOf(LoadRefusedException::class.java)

        close(host)

        assertThatThrownBy { run(host, mapping = CHECKED) }.isInstanceOf(LoadRefusedException::class.java).hasMessageContaining("closed")
        runner(host).run(LoadRequest(LoadMapping.parse(CHECKED), FolderLoadSource(folder), TENANT_A, KEY, reopen = true))
        run(host, mapping = CHECKED)
    }

    @Test
    fun `a close raises the series above the old numbers again`() {
        val host = host()
        write("clients", clients(1))
        write("bills", listOf(bill(1, 10, "INV-41")))
        run(host, mapping = WITH_SERIES)
        assertThat(check(host, WITH_SERIES).verdict).isEqualTo("passed")
        inSystem(host) { host.entities.createNativeQuery("delete from eolent_sequence").executeUpdate() }

        close(host, WITH_SERIES)

        val line = LineNumber(UUID.randomUUID())
        inSystem(host) { host.entities.persist(line) }
        assertThat(line.number).isEqualTo("42")
    }

    @Test
    fun `a check in code is judged like any other`() {
        val host = host(extra = listOf(StoredBalance::class.java))
        write("clients", clients(1))
        write("bills", listOf(oneBill()))
        run(host, mapping = CHECKED)

        val report = check(host)

        assertThat(report.verdict).isEqualTo("failed")
        assertThat(differences(report)).contains("Stored balance north 10 12.5 2.5 false")
        assertThat(
            check(
                host,
                accepted =
                    acceptance(
                        ofCheck("Stored balance", "2.5", "rounding of the old system", "north"),
                        ofCheck("Billed per month", "-3378.75", "unused", "2024-03"),
                    ),
            ).verdict,
        ).isEqualTo("passed")
    }

    @Test
    fun `an entity that no check names is compared by its rows, numbers and values and the report says so`() {
        val host = host()
        write("clients", clients(1))
        write("bills", listOf(oneBill()))
        run(host, mapping = UNCHECKED)
        val written = folder.resolve("uncompared")

        val report = check(host, UNCHECKED, report = written)

        assertThat(report.verdict).isEqualTo("passed")
        assertThat(report.sums.map { "${it.check} ${it.source} ${it.target}" })
            .contains("Customers 1 1", "rows:Sales.Invoice 1 1", "sum:Sales.Invoice.total 101.5 101.5", "values:Sales.Invoice.total 1 1")
        assertThat(report.sums).allMatch { it.difference == "0" }
        assertThat(report.notCompared.single().values).contains("total")
        assertThat(report.notCompared.map { it.entity to it.summed }).containsExactly("Sales.Invoice" to listOf("total"))
        val json = JsonMapper().readTree(Files.readString(written.resolve("report.json")))
        assertThat(
            json
                .get("notCompared")
                .get(0)
                .get("entity")
                .asString(),
        ).isEqualTo("Sales.Invoice")
        assertThat(Files.readString(written.resolve("report.html")))
            .contains("PASSED: what was compared agrees", "No check compares Sales.Invoice")

        host.sql("select new_id from eolent_load_map where entity = 'Sales.Invoice'") { host.uuid(it.getObject(1)) }.single().let { id ->
            inSystem(host) { host.entities.remove(host.entities.find(Invoice::class.java, id)) }
        }

        assertThat(differences(check(host, UNCHECKED)))
            .containsExactly("rows:Sales.Invoice  1 0 -1 false", "sum:Sales.Invoice.total  101.5 0 -101.5 false")
    }

    @Test
    fun `a value of the old row that the record does not hold fails the check of an entity that no check names`() {
        val host = host()
        write("clients", clients(1))
        write("bills", listOf(oneBill()))
        run(host, mapping = UNCHECKED)
        // The old row says another amount than it did when it was loaded.
        write("bills", listOf(oneBill().also { it["net"] = 999999 }))

        val report = check(host, UNCHECKED)

        assertThat(report.verdict).isEqualTo("failed")
        val sum = report.sums.single { it.check == "values:Sales.Invoice.total" }
        assertThat(sum.source to sum.target).isEqualTo("1" to "0")
        assertThat(report.listed.single { it.code == "value-differs" }.field).isEqualTo("total")
    }

    @Test
    fun `an old row without a list does not compare the items that the module keeps`() {
        val host = host(properties = mapOf("sales.parts" to "true"))
        val clients = clients(2)
        clients[0]["data"] = """[{"qty":2},{"qty":3}]"""
        clients[1]["data"] = null
        write("clients", clients)
        write("bills", listOf(oneBill()))
        val mapping =
            CHECKED
                .replace(""""join": ["first", "last"] }""", """"join": ["first", "last"] }, "profile": { "column": "data" }""")
                .replace("""{ "id": "Customers", "kind": "count", "table": "clients", "target": { "entity": "Sales.Customer" } },""", "")
                // The expected total is that of the many bills of the other tests; this one has one bill.
                .replace(""", "expected": "3480.00"""", "")
        run(host, mapping = mapping)

        val report = check(host, mapping)

        assertThat(report.verdict).isEqualTo("passed")
        assertThat(report.sums.map { "${it.check} ${it.source} ${it.target}" })
            .contains("rows:Sales.Customer.profile 2 2", "sum:Sales.Customer.profile.qty 5 5")
    }

    @Test
    fun `a text that the module stores in another form is compared in that form`() {
        val host = host()
        write("clients", clients(1))
        write("bills", listOf(oneBill()))
        run(host, mapping = UNCHECKED)
        // The old row writes the same number with punctuation, which the writer says the module does not keep.
        write("bills", listOf(oneBill().also { it["no"] = it["no"].toString().toList().joinToString(".") }))

        val report = check(host, UNCHECKED)

        assertThat(report.verdict).isEqualTo("passed")
        val sum = report.sums.single { it.check == "values:Sales.Invoice.number" }
        assertThat(sum.source to sum.target).isEqualTo("1" to "1")
    }

    @Test
    fun `a check in code that says it compares an entity stands for the checks of the mapping`() {
        val host = host(extra = listOf(InvoicesCompared::class.java))
        write("clients", clients(1))
        write("bills", listOf(oneBill()))
        run(host, mapping = UNCHECKED)

        val report = check(host, UNCHECKED)

        assertThat(report.notCompared).isEmpty()
        assertThat(report.sums.map { it.check }).containsExactly("Customers")
    }

    @Test
    fun `a check in code that says it compares an entity that no module declares is refused`() {
        val host = host(extra = listOf(MisnamedCompared::class.java))
        write("clients", clients(1))
        write("bills", listOf(oneBill()))
        run(host, mapping = UNCHECKED)

        assertThatThrownBy { check(host, UNCHECKED) }
            .isInstanceOf(LoadRefusedException::class.java)
            .hasMessageContaining("Sales.Invoices, which no installed module declares")
    }

    @Test
    fun `a check of an unknown kind or a sum without a field is refused when the mapping is read`() {
        assertThatThrownBy { LoadMapping.parse(CHECKED.replace(""""kind": "count"""", """"kind": "Sum"""")) }
            .isInstanceOf(LoadRefusedException::class.java)
            .hasMessageContaining("/checks/0/kind")
        assertThatThrownBy { LoadMapping.parse(CHECKED.replace(""", "field": "total" } },""", " } },")) }
            .isInstanceOf(LoadRefusedException::class.java)
            .hasMessageContaining("field")
    }

    @Test
    fun `a new value of a sum that is not a number is counted apart and not as zero alone`() {
        val host = host()
        write("clients", clients(1))
        write("bills", listOf(oneBill()))
        run(host)
        val text =
            CHECKED.replace(
                """"columns": ["net", "tax"], "target": { "entity": "Sales.Invoice", "field": "total" }""",
                """"columns": ["id"], "target": { "entity": "Sales.Invoice", "field": "number" }""",
            )

        // Without "by" the report names no group, so the second line is the count of the unreadable values.
        assertThat(differences(check(host, text)).filter { it.startsWith("Amounts billed ") })
            .containsExactly("Amounts billed  1 0 -1 false", "Amounts billed  0 1 1 false")
    }

    @Test
    fun `rows left out by where are a difference until the check says only`() {
        val host = host()
        write("clients", clients(2))
        write("bills", listOf(oneBill()))
        val some =
            CHECKED.replace(
                """"from": "clients", """,
                """"from": "clients", "where": [{ "column": "code", "equals": "C001" }], """,
            )
        run(host, mapping = some)

        assertThat(differences(check(host, some)).filter { it.startsWith("Customers ") }).containsExactly("Customers  2 1 -1 false")

        val only =
            some.replace(
                """"table": "clients", """,
                """"table": "clients", "only": { "column": "code", "equals": "C001" }, """,
            )
        assertThat(differences(check(host, only)).filter { it.startsWith("Customers ") }).isEmpty()
    }

    @Test
    fun `a check that names a secret column is refused`() {
        val host = host()
        write("clients", clients(1))
        write("bills", listOf(oneBill()))
        run(host, mapping = CHECKED)

        assertThatThrownBy { check(host, CHECKED.replace("\"columns\": [\"net\", \"tax\"]", "\"columns\": [\"password\"]")) }
            .isInstanceOf(LoadRefusedException::class.java)
    }

    @Test
    fun `a reference without a target is reported by the check and does not block the close`() {
        val host = host()
        write("clients", listOf(person(1), person(3, referrer = 99)))
        write("deals", emptyList())
        run(host, mapping = PEOPLE)

        val report = check(host, PEOPLE)

        assertThat(report.verdict).isEqualTo("passed")
        assertThat(report.marked.map { "${it.legacyId} ${it.field} ${it.code}" })
            .containsExactly("oldshop:clients:3 referredById unresolved")
        close(host, PEOPLE)
        assertThatThrownBy { run(host, mapping = PEOPLE) }.isInstanceOf(LoadRefusedException::class.java)
    }

    // The batch is written once without savepoints, given up and written again row by row: its creates run twice.
    @Test
    fun `a row that fails inside a batch leaves the rows before it written exactly once`(output: CapturedOutput) {
        val host = host()
        writeSample()
        val calls = ConcurrentHashMap<String, Int>()
        host.switches.before = { code ->
            calls.merge(code, 1, Int::plus)
            require(code != "INV-5") { "The value '$VALUE' is not allowed." }
        }

        val result = run(host, batchSize = 10)

        assertThat(calls["INV-4"]).isEqualTo(2)
        val rejected = result.rejected.single()
        assertThat(listOf(rejected.entity, rejected.legacyId, rejected.code))
            .containsExactly("Sales.Invoice", "oldshop:bills:5", "Eolent.Validation.Invalid")
        assertThat(result.rejected.toString()).doesNotContain(VALUE)
        assertThat(output.all).doesNotContain(VALUE)
        val customers = host.customers()
        val invoices = host.invoices()
        assertThat(listOf(customers.size, invoices.size, host.count("eolent_load_map")))
            .containsExactly(CUSTOMERS, INVOICES - 1, CUSTOMERS + INVOICES - 1)
        // What each invoice adds to its customer is added once.
        assertThat(customers.sumOf { it.invoiceTotal }).isEqualByComparingTo(invoices.sumOf { it.total })
        assertThat(listOf(host.counted("Sales.Customer"), host.counted("Sales.Invoice"))).containsExactly(CUSTOMERS, INVOICES - 1)
    }

    // An exception of a module outside a row stops the run or the check; what it says stays where it was thrown.
    @Test
    fun `no text of an exception of a module reaches the failure of a run or a check`(output: CapturedOutput) {
        val host = host(extra = listOf(BrokenCheck::class.java))
        writeSample()
        host.switches.rebuilding = { throw IllegalArgumentException("The value '$VALUE' is not allowed.") }

        val run = catchThrowableOfType(LoadFailedException::class.java) { run(host) }
        host.switches.rebuilding = null
        run(host)
        val check = catchThrowableOfType(LoadFailedException::class.java) { check(host) }

        for (failure in listOf(run, check)) {
            assertThat(failure.message).contains("IllegalArgumentException")
            assertThat(failure.cause).isNull()
            assertThat(failure.stackTraceToString()).doesNotContain(VALUE)
        }
        assertThat(output.all).doesNotContain(VALUE)
    }
}
