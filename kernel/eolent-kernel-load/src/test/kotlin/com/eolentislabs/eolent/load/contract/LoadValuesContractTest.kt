package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.load.LoadFailedException
import com.eolentislabs.eolent.load.LoadRefusedException
import com.eolentislabs.eolent.load.LoadSeries
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.math.BigDecimal
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private val MARKING =
    """
    { "mappingVersion": "1", "source": "oldshop", "timeZone": "America/Sao_Paulo",
      "entities": [
        { "target": "Sales.Customer", "from": "clients", "key": ["id"],
          "fields": { "code": { "column": "code" }, "name": { "join": ["first", "last"], "default": "unknown" }, "note": { "column": "note" } } },
        { "target": "Sales.Invoice", "from": "bills", "key": ["id"],
          "fields": { "customerId": { "ref": "Sales.Customer", "column": "client_id" }, "number": { "column": "no" }, "total": { "column": "net", "round": true },
                      "issuedOn": { "column": "issued", "default": "2000-01-01" }, "paidAt": { "column": "paid" } } },
        { "target": "Sales.Deal", "from": "deals", "key": ["id"], "fields": { "title": { "column": "title" } } }
      ] }
    """.trimIndent()

internal val WITH_SERIES =
    """
    { "mappingVersion": "1", "source": "oldshop", "timeZone": "UTC",
      "series": [{ "shape": "INV-{n}", "fields": [{ "entity": "Sales.Invoice", "field": "number" }] }],
      "entities": [
        { "target": "Sales.Customer", "from": "clients", "key": ["id"], "fields": { "code": { "column": "code" }, "name": { "column": "first" } } },
        { "target": "Sales.Invoice", "from": "bills", "key": ["id"],
          "fields": { "customerId": { "ref": "Sales.Customer", "column": "client_id" }, "number": { "column": "no" }, "total": { "column": "net" }, "issuedOn": { "value": "2024-01-01" } } }
      ] }
    """.trimIndent()

private val WITH_USERS =
    """
    { "mappingVersion": "1", "source": "oldshop", "timeZone": "UTC",
      "users": { "from": "people", "key": "id", "signInName": "login", "email": "email", "active": "active" },
      "entities": [
        { "target": "Sales.Customer", "from": "clients", "key": ["id"], "fields": { "code": { "column": "code" }, "name": { "column": "first" } } },
        { "target": "Sales.Invoice", "from": "bills", "key": ["id"],
          "fields": { "customerId": { "ref": "Sales.Customer", "column": "client_id" }, "number": { "column": "no" }, "total": { "column": "net" }, "issuedOn": { "value": "2024-01-01" },
                      "sellerId": { "user": "seller" } } }
      ] }
    """.trimIndent()

/** Marks, the values that the mapping changes, users and number series. */
@Suppress("FunctionNaming", "MaxLineLength", "LargeClass")
class LoadValuesContractTest : LoadHarness() {
    open class SeriesOfTwoFields {
        @Bean
        open fun codes(): LoadSeries = LoadSeries("Sales.Customer", "code") { "sales.line" }

        @Bean
        open fun notes(): LoadSeries = LoadSeries("Sales.Customer", "note") { "sales.line" }
    }

    open class StoreThatCannotRaise {
        @Bean
        @Primary
        open fun cannotRaise(): SequenceAdmin =
            object : SequenceAdmin {
                override fun ensure(
                    key: String,
                    first: Long,
                ) = Unit

                override fun last(key: String): Long? = null
            }
    }

    private fun bill(
        id: Int,
        net: Any?,
        number: String = "",
        issued: String? = null,
        paid: String? = null,
    ): MutableMap<String, Any?> =
        mutableMapOf("id" to id, "client_id" to 1, "no" to number.ifEmpty { "X-$id" }, "net" to net, "issued" to issued, "paid" to paid)

    private fun marks(host: Host): List<String> =
        host.sql(
            "select m.legacy_id, k.code, k.field from eolent_load_mark k join eolent_load_map m on m.new_id = k.record_id and m.tenant_id = k.tenant_id",
        ) { "${it.getString(1)} ${it.getString(2)} ${it.getString(3)}".trimEnd() }

    private fun total(
        host: Host,
        number: String,
    ): BigDecimal = host.invoices().single { it.number == number }.total

    private fun inSystem(
        host: Host,
        work: () -> Unit,
    ) = TenantContext.inTenant(TENANT_A) {
        RecordScopes.runAsSystem { host.context.getBean(UnitOfWork::class.java).run { work() } }
    }

    @Test
    fun `a record that breaks a rule the module names is marked and no other rule is passed`() {
        val host = host()
        val clients = clients(2)
        clients[1]["first"] = null
        clients[1]["last"] = " "
        write("clients", clients)
        write(
            "bills",
            listOf(
                bill(1, -5, issued = "2024-03-05"),
                bill(2, BigDecimal("1.005"), paid = "2024-03-31T00:30:00"),
                bill(3, 2_000_000, issued = "2024-03-05"),
                bill(4, "SECRET", issued = "2024-03-05"),
            ),
        )
        write("deals", listOf(mapOf("id" to 1, "title" to "  a deal  ")))

        val result = run(host, mapping = MARKING)

        assertThat(marks(host))
            .containsExactlyInAnyOrder(
                "oldshop:bills:1 Sales.Invoices.NegativeTotal total",
                "oldshop:bills:2 defaulted issuedOn",
                "oldshop:clients:2 defaulted name",
                "oldshop:deals:1 no-owner",
            )
        assertThat(result.marked.map { "${it.legacyId} ${it.code} ${it.field}".trimEnd() }).containsExactlyInAnyOrderElementsOf(marks(host))
        // A rule that the writer does not name, and a value of a wrong type, are not passed.
        assertThat(result.rejected.map { "${it.legacyId} ${it.field} ${it.code}" })
            .containsExactlyInAnyOrder("oldshop:bills:3 total Sales.Invoices.TooLarge", "oldshop:bills:4 total Eolent.Validation.Invalid")
        assertThat(total(host, "X-1")).isEqualByComparingTo("-5")
        // Rounded half away from zero, and reported with the difference.
        assertThat(total(host, "X-2")).isEqualByComparingTo("1.01")
        assertThat(result.changedValues.single { it.rule == "rounded" }.difference).isEqualByComparingTo("0.005")
        assertThat(
            result.changedValues.map {
                listOf(it.entity, it.field, it.rule, it.count)
            },
        ).contains(listOf("Sales.Deal", "title", "trimmed", 1))
        // A time that does not exist in the zone of the mapping is listed. (Sao Paulo has no gap in 2024, so none is.)
        assertThat(result.listed).noneMatch { it.code == "inexact-time" }
    }

    @Test
    fun `a reference to a deleted record is rejected`() {
        val host = host()
        write("clients", clients(1))
        write("bills", emptyList())
        run(host)
        val id = host.customers().single().id
        inSystem(host) { host.entities.remove(host.entities.find(Customer::class.java, id)) }

        val bill = bills(1)[0]
        bill["client_id"] = 1
        write("bills", listOf(bill))
        val result = run(host)

        assertThat(result.rejected.map { it.code }).containsExactly("Eolent.Validation.UnknownValue")
    }

    // The number that a record typed into the application gets next.
    private fun nextNumber(host: Host): String {
        val line = LineNumber(UUID.randomUUID())
        inSystem(host) { host.entities.persist(line) }
        return checkNotNull(line.number)
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["C005"])
    fun `a create that goes on after a failed save is written again row by row`(failsFor: String?) {
        val host = host()
        write("clients", clients(5))
        write("bills", emptyList())
        host.switches.failedSaveFor = failsFor

        val result = run(host)

        assertThat(result.rejected).isEmpty()
        assertThat(host.customers()).hasSize(5)
        // The batch without savepoints is given up: every row of it is created a second time. The failure is in the last
        // row, so nothing after it would show it.
        assertThat(host.switches.creates).isEqualTo(if (failsFor == null) 5 else 10)
    }

    @Test
    fun `a failure that a create caught, of no database, has the batch written row by row`() {
        val host = host()
        write("clients", clients(5))
        write("bills", emptyList())
        host.switches.failedCheckFor = "C005"

        val result = run(host)

        assertThat(result.rejected).isEmpty()
        assertThat(host.customers()).hasSize(5)
        assertThat(host.switches.creates).isEqualTo(10)
    }

    @Test
    fun `a series goes on after the highest old number and is never lowered`() {
        val host = host()
        write("clients", clients(1))
        write("bills", listOf(bill(1, 1, "INV-7"), bill(2, 1, "INV-0030"), bill(3, 1, "OLD-99")))

        val result = run(host, mapping = WITH_SERIES)

        assertThat(result.listed.filter { it.code == "outside-series" }.map { it.legacyId }).containsExactly("oldshop:bills:3")
        assertThat(nextNumber(host)).isEqualTo("31")
        run(host, mapping = WITH_SERIES)
        assertThat(nextNumber(host)).isEqualTo("32")
    }

    @Test
    fun `a run that stops half way has raised the series already`() {
        val host = host()
        write("clients", clients(1))
        write("bills", listOf(bill(1, 1, "INV-7"), bill(2, 1, "INV-30")))
        host.switches.before = { error("the process stops") }

        assertThatThrownBy { run(host, mapping = WITH_SERIES) }.isInstanceOf(LoadFailedException::class.java)

        host.switches.before = null
        assertThat(nextNumber(host)).isEqualTo("31")
    }

    @Test
    fun `a series with a year is raised per year`() {
        val host = host()
        val mapping = WITH_SERIES.replace("INV-{n}", "INV-{yyyy}-{n}")
        write("clients", clients(1))
        write("bills", listOf(bill(1, 1, "INV-2023-007"), bill(2, 1, "INV-2023-12"), bill(3, 1, "INV-2024-3"), bill(4, 1, "INV-7")))

        val result = run(host, mapping = mapping)

        assertThat(result.listed.filter { it.code == "outside-series" }.map { it.legacyId }).containsExactly("oldshop:bills:4")
        val series = host.context.getBean(SequenceAdmin::class.java)
        TenantContext.inTenant(TENANT_A) {
            assertThat(listOf(series.last("sales.line:2023"), series.last("sales.line:2024"))).containsExactly(12L, 3L)
        }
    }

    @Test
    fun `a store that cannot raise a series refuses the run before it writes`() {
        val host = host(extra = listOf(StoreThatCannotRaise::class.java))
        write("clients", clients(1))
        write("bills", listOf(bill(1, 1, "INV-7")))

        assertThatThrownBy { run(host, mapping = WITH_SERIES) }.isInstanceOf(LoadRefusedException::class.java)

        assertThat(host.count("eolent_load_map")).isZero()
    }

    @ParameterizedTest
    // Two old rows with one number, also written with zeros in front; and a number that a record typed into the application holds.
    @CsvSource("INV-5, INV-005, ", "INV-6, INV-5, INV-5")
    fun `a load that would make a number twice is refused before it writes`(
        first: String,
        second: String,
        typed: String?,
    ) {
        val host = host()
        if (typed != null) {
            inSystem(host) {
                host.entities.persist(Invoice(UUID.randomUUID(), UUID.randomUUID(), typed, BigDecimal.ONE, LocalDate.of(2024, 1, 1)))
            }
        }
        write("clients", clients(1))
        write("bills", listOf(bill(1, 1, first), bill(2, 1, second)))

        assertThatThrownBy { run(host, mapping = WITH_SERIES) }
            .isInstanceOf(LoadRefusedException::class.java)
            .satisfies({ assertThat(it.message?.replace("INV-{n}", "")).doesNotContain("INV-5", "oldshop") })

        assertThat(host.count("eolent_load_map")).isZero()
    }

    @Test
    fun `one old row that holds its number in two fields is not a duplicate`() {
        val host = host(extra = listOf(SeriesOfTwoFields::class.java))
        val mapping =
            """
            { "mappingVersion": "1", "source": "oldshop", "timeZone": "UTC",
              "series": [{ "shape": "INV-{n}", "fields": [{ "entity": "Sales.Customer", "field": "code" }, { "entity": "Sales.Customer", "field": "note" }] }],
              "entities": [
                { "target": "Sales.Customer", "from": "clients", "key": ["id"],
                  "fields": { "code": { "column": "code" }, "name": { "column": "first" }, "note": { "column": "last" } } }
              ] }
            """.trimIndent()

        fun client(
            id: Int,
            code: String,
            note: String,
        ) = mapOf("id" to id, "code" to code, "first" to "Ann", "last" to note)
        write("clients", listOf(client(1, "INV-4", "INV-4"), client(2, "INV-5", "INV-6")))

        assertThat(run(host, mapping = mapping).entries[0].created).isEqualTo(2)

        write("clients", listOf(client(3, "INV-7", "INV-7"), client(4, "INV-8", "INV-7")))
        assertThatThrownBy { run(host, mapping = mapping) }.isInstanceOf(LoadRefusedException::class.java)
    }

    @Test
    fun `users come from the users file and a missing one is listed and not made`() {
        val host = host()
        val file = folder.resolve("users.csv")
        val users = host.context.getBean(Users::class.java)
        val (ann, bob, other) = List(3) { UUID.randomUUID() }
        users.all +=
            listOf(
                Triple(TENANT_A, ann, "ann@example.com"),
                Triple(TENANT_A, bob, "bob@example.com"),
                Triple(TENANT_B, other, "cyd@example.com"),
            )
        write(
            "people",
            listOf(
                mapOf("id" to 1, "login" to "ann", "email" to "Ann@Example.com", "active" to true),
                mapOf("id" to 2, "login" to "=1+1", "email" to "robert@old.example.com", "active" to false),
                mapOf("id" to 3, "login" to "cyd, \"C\"", "email" to "cyd@example.com", "active" to true),
            ),
        )
        write("clients", clients(1))
        write("bills", (1..3).map { bill(it, 1).apply { put("seller", it) } })

        assertThatThrownBy { run(host, mapping = WITH_USERS) }.isInstanceOf(LoadRefusedException::class.java)
        val result = run(host, mapping = WITH_USERS, usersFile = file)

        fun sellers() = host.invoices().sortedBy { it.number }.map { "${it.number} ${it.sellerId ?: ""}" }
        assertThat(sellers()).containsExactly("X-1 $ann", "X-2 ", "X-3 ")
        // The user of another tenant is nobody here.
        assertThat(result.listed.filter { it.code == "unmatched-user" }.map { it.legacyId })
            .containsExactlyInAnyOrder("oldshop:people:2", "oldshop:people:3")
        val lines = Files.readAllLines(file).toMutableList()
        assertThat(lines)
            .containsExactly(
                "oldId,signInName,email,active,userId",
                "1,ann,Ann@Example.com,true,$ann",
                "2,'=1+1,robert@old.example.com,false,",
                "3,\"cyd, \"\"C\"\"\",cyd@example.com,true,",
            )
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------")
        }

        // A person completes the file; a user of another tenant is not taken from it.
        lines[2] += bob.toString()
        lines[3] += other.toString()
        Files.write(file, lines)
        val again = run(host, mapping = WITH_USERS, usersFile = file)

        assertThat(Files.readAllLines(file)).containsExactlyElementsOf(lines)
        assertThat(again.listed.filter { it.code == "unmatched-user" }.map { it.legacyId }).containsExactly("oldshop:people:3")
    }

    @Test
    fun `every cell of the users file that a spreadsheet would run is held back, and read back as it was`() {
        val host = host()
        val file = folder.resolve("users.csv")
        val ann = UUID.randomUUID()
        host.context.getBean(Users::class.java).all += Triple(TENANT_A, ann, "ann@example.com")
        write("people", listOf(mapOf("id" to -1, "login" to "@ann", "email" to "+a@old.example.com", "active" to "=2+3")))
        write("clients", clients(1))
        write("bills", listOf(bill(1, 1).apply { put("seller", -1) }))

        val first = run(host, mapping = WITH_USERS, usersFile = file)

        assertThat(first.listed.map { it.code }).contains("unmatched-user")
        val lines = Files.readAllLines(file)
        assertThat(lines[1]).isEqualTo("'-1,'@ann,'+a@old.example.com,'=2+3,")
        lines[1] += ann.toString()
        Files.write(file, lines)

        val again = run(host, mapping = WITH_USERS, usersFile = file)

        assertThat(Files.readAllLines(file)).containsExactlyElementsOf(lines)
        assertThat(again.listed.map { it.code }).doesNotContain("unmatched-user")
    }

    @Test
    fun `a number with too many places in a part of a part rejects the row`() {
        val host = host()
        write("clients", clients(1))
        val bills = bills(2)
        bills[0]["client_id"] = 1
        bills[0]["rate"] = BigDecimal("1.25")
        bills[1]["client_id"] = 1
        bills[1]["rate"] = BigDecimal("1.255")
        write("bills", bills)

        val result = run(host, mapping = MAPPING.replace(""""issuedOn":""", """"discountRate": { "column": "rate" }, "issuedOn":"""))

        assertThat(result.rejected.map { listOf(it.legacyId, it.code, it.field) })
            .containsExactly(listOf("oldshop:bills:2", "Eolent.Validation.Invalid", "terms/discount/rate"))
        assertThat(host.invoices().map { it.terms.discount.rate })
            .usingElementComparator(
                Comparator {
                    a,
                    b,
                    ->
                    a!!.compareTo(b)
                },
            ).containsExactly(BigDecimal("1.25"))
    }

    @Test
    fun `a time that does not exist or exists twice is listed`() {
        val host = host()
        write("clients", clients(1))
        write(
            "bills",
            listOf(
                bill(1, 1, paid = "2024-03-31T02:30:00"),
                bill(2, 1, paid = "2024-10-27T02:30:00"),
                bill(3, 1, paid = "2024-05-01T02:30:00"),
            ),
        )
        val mapping =
            MARKING
                .replace("America/Sao_Paulo", "Europe/Prague")
                .replace(
                    """{ "target": "Sales.Deal", "from": "deals", "key": ["id"], "fields": { "title": { "column": "title" } } }""",
                    """{ "target": "Sales.Deal", "from": "clients", "alias": "none", "key": ["id"], "where": [{ "column": "id", "equals": 0 }], "fields": { "title": { "column": "code" } } }""",
                )

        val result = run(host, mapping = mapping)

        assertThat(
            result.listed
                .filter {
                    it.code == "inexact-time"
                }.map { it.legacyId },
        ).containsExactlyInAnyOrder("oldshop:bills:1", "oldshop:bills:2")
        // Forward over the gap; the earlier of the two.
        assertThat(
            host
                .invoices()
                .sortedBy { it.number }
                .take(2)
                .map { it.paidAt },
        ).containsExactly(Instant.parse("2024-03-31T01:30:00Z"), Instant.parse("2024-10-27T00:30:00Z"))
    }
}
