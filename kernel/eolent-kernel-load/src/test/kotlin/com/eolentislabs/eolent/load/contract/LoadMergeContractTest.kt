package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.loading.LoadErasure
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadCheckRequest
import com.eolentislabs.eolent.load.LoadDuplicatesRequest
import com.eolentislabs.eolent.load.LoadDuplicatesResult
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadRefusedException
import com.eolentislabs.eolent.load.LoadReport
import com.eolentislabs.eolent.load.LoadRequest
import com.eolentislabs.eolent.load.LoadResult
import com.eolentislabs.eolent.load.LoadRunnerFactory
import com.eolentislabs.eolent.load.LoadUnconfirmedGroup
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

private val MERGING =
    """
    { "mappingVersion": "1", "source": "oldshop", "timeZone": "UTC",
      "entities": [
        { "target": "Sales.Customer", "from": "clients", "key": ["id"], "fields": { "code": { "column": "code" }, "name": { "column": "first" } } },
        { "target": "Sales.Invoice", "from": "bills", "key": ["id"],
          "fields": { "customerId": { "ref": "Sales.Customer", "column": "client_id" }, "number": { "column": "no" }, "total": { "column": "net" }, "issuedOn": { "value": "2024-01-01" } } }
      ],
      "series": [{ "shape": "INV-{n}", "fields": [{ "entity": "Sales.Invoice", "field": "number" }] }],
      "merge": [{ "entity": "Sales.Customer", "by": [{ "field": "name", "compare": "lettersAndDigits" }] }],
      "checks": [{ "id": "Customers", "kind": "count", "table": "clients", "target": { "entity": "Sales.Customer" } }] }
    """.trimIndent()

private const val FIRST = "oldshop:clients:1"
private const val SECOND = "oldshop:clients:2"

/** Duplicates and merges (hub `spec/load.md` section 10). */
@Suppress("FunctionNaming", "MaxLineLength")
class LoadMergeContractTest : LoadHarness() {
    private val mergeFile: Path get() = folder.resolve("merge.csv")

    private fun company(
        id: Int,
        name: String,
    ): Map<String, Any?> = mapOf("id" to id, "code" to "C$id", "first" to name)

    private fun bill(
        id: Int,
        net: Int,
        number: String,
        client: Int = 1,
    ): Map<String, Any?> = mapOf("id" to id, "client_id" to client, "no" to number, "net" to net)

    // Two entries of one company and another one; each of the two has a bill.
    private fun writeCompanies() {
        write("clients", listOf(company(1, "Acme s.r.o."), company(2, "ACME, sro"), company(3, "Beta")))
        write("bills", listOf(bill(1, 10, "INV-1"), bill(2, 20, "INV-2", client = 2)))
    }

    private fun runner(host: Host) =
        host.context
            .getBean(LoadRunnerFactory::class.java)
            .runner()

    private fun duplicates(host: Host): LoadDuplicatesResult =
        runner(host).duplicates(
            LoadDuplicatesRequest(LoadMapping.parse(MERGING), FolderLoadSource(folder), TENANT_A, mergeFile),
        )

    private fun mergingRun(
        host: Host,
        mapping: String = MERGING,
        deleteGone: Boolean = false,
        batchSize: Int = 10,
    ): LoadResult =
        runner(host).run(
            LoadRequest(
                LoadMapping.parse(mapping),
                FolderLoadSource(folder),
                TENANT_A,
                KEY,
                batchSize = batchSize,
                mergeFile = mergeFile,
                deleteGone = deleteGone,
                confirm = { true },
            ),
        )

    private fun check(
        host: Host,
        mapping: String,
    ): LoadReport = runner(host).check(LoadCheckRequest(LoadMapping.parse(mapping), FolderLoadSource(folder), TENANT_A))

    private fun confirmAll() {
        val lines =
            Files.readAllLines(mergeFile).mapIndexed { i, line ->
                if (i == 0) line else line.replace(",yes,,", ",yes,yes,").replace(",no,,", ",no,yes,")
            }
        Files.write(mergeFile, lines)
    }

    // Each customer with the numbers of the bills that point to it.
    private fun companies(host: Host): List<String> {
        val bills = host.invoices()
        return host
            .customers()
            .map { c ->
                "${c.code} ${bills.filter { it.customerId == c.id }.map { it.number }.sorted().joinToString("+")}".trimEnd()
            }.sorted()
    }

    private fun keys(host: Host): Map<String, UUID> =
        host
            .sql("select legacy_id, new_id from eolent_load_map where entity = 'Sales.Customer'") {
                it.getString(1) to host.uuid(it.getObject(2))
            }.toMap()

    @Test
    fun `duplicates are grouped into a file and nothing is merged before a person confirms`() {
        val host = host()
        writeCompanies()

        val found = duplicates(host)

        assertThat(found).isEqualTo(LoadDuplicatesResult(1, 1))
        assertThat(Files.readAllLines(mergeFile)).containsExactly(
            "entity,group,legacyId,survivor,confirmed,name",
            "Sales.Customer,g1,$FIRST,yes,,Acme s.r.o.",
            "Sales.Customer,g1,$SECOND,no,,\"ACME, sro\"",
        )
        assertThat(host.count("eolent_load_map")).isZero()
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(mergeFile))).isEqualTo("rw-------")
        }

        // One confirmed line of two is no confirmation.
        Files.writeString(
            mergeFile,
            "entity,group,legacyId,survivor,confirmed\nSales.Customer,g1,$FIRST,yes,yes\nSales.Customer,g1,$SECOND,no,\n",
        )
        val run = mergingRun(host)
        assertThat(run.entries[0].merged).isZero()
        assertThat(run.unconfirmedGroups).containsExactly(LoadUnconfirmedGroup("Sales.Customer", "g1", 1, 1))
        assertThat(companies(host)).containsExactly("C1 INV-1", "C2 INV-2", "C3")
    }

    @Test
    fun `a merged row that cannot be loaded is rejected and listed`() {
        val host = host()
        writeCompanies()
        duplicates(host)
        confirmAll()
        write("clients", listOf(company(1, "Acme s.r.o."), company(2, "ACME, sro") + ("code" to "C\u0000"), company(3, "Beta")))

        val run = mergingRun(host)

        assertThat(listOf(run.entries[0].created, run.entries[0].merged, run.entries[0].rejected)).containsExactly(2, 0, 1)
        assertThat(run.rejected.map { "${it.legacyId} ${it.field}" }).containsExactly("$SECOND code")
        assertThat(check(host, MERGING).rejected.map { it.legacyId }).containsExactly(SECOND)
    }

    @Test
    fun `a confirmed group becomes one record with the children of all and every key in the map`() {
        val host = host()
        writeCompanies()
        duplicates(host)
        confirmAll()

        val run = mergingRun(host)

        assertThat(companies(host)).containsExactly("C1 INV-1+INV-2", "C3")
        assertThat(listOf(run.entries[0].read, run.entries[0].created, run.entries[0].merged)).containsExactly(3, 2, 1)
        assertThat(run.listed.map { "${it.legacyId} ${it.code}" }).containsExactly("$SECOND merge-difference")
        val keys = keys(host)
        assertThat(keys).hasSize(3)
        val one = keys.getValue(FIRST)
        assertThat(keys.getValue(SECOND)).isEqualTo(one)
        val report = check(host, MERGING)
        assertThat(report.verdict).isEqualTo("passed")
        assertThat(report.merged.map { it.legacyId to it.into }).containsExactly(SECOND to FIRST)
        assertThat(report.counts[0].merged).isEqualTo(1)

        // Again, and with the file gone: what is merged stays merged and writes nothing.
        Files.delete(mergeFile)
        // One row a page: the merged rows of earlier runs are read page by page.
        val again = mergingRun(host, batchSize = 1)
        assertThat(listOf(again.entries[0].unchanged, again.entries[0].updated, again.entries[0].merged)).containsExactly(2, 0, 1)
        assertThat(companies(host)).containsExactly("C1 INV-1+INV-2", "C3")

        // Erasing the record leaves a tombstone for each of its old rows, and neither comes back.
        TenantContext.inTenant(TENANT_A) {
            RecordScopes.runAsSystem {
                host.context.getBean(UnitOfWork::class.java).run {
                    host.context.getBean(LoadErasure::class.java).forget("Sales.Customer", one)
                    host.entities
                        .createQuery("select i from Invoice i where i.customerId = :id", Invoice::class.java)
                        .setParameter("id", one)
                        .resultList
                        .forEach(host.entities::remove)
                    host.entities.remove(host.entities.find(Customer::class.java, one))
                }
            }
        }
        assertThat(host.count("eolent_load_tombstone")).isEqualTo(2)
        val after = mergingRun(host)
        assertThat(listOf(after.entries[0].erased, after.entries[0].created)).containsExactly(2, 0)
        assertThat(companies(host)).containsExactly("C3")
    }

    @Test
    fun `a sum over merged rows says how much of the difference they make`() {
        val host = host()
        writeCompanies()
        val mapping =
            MERGING
                .replace(
                    """"Sales.Customer", "by": [{ "field": "name", "compare": "lettersAndDigits" }]""",
                    """"Sales.Invoice", "by": [{ "field": "number" }]""",
                ).replace(
                    """"checks": [""",
                    """"checks": [{ "id": "Billed", "kind": "sum", "table": "bills", "columns": ["net"], "target": { "entity": "Sales.Invoice", "field": "total" } }, """,
                )
        write("bills", listOf(bill(1, 10, "INV-1"), bill(2, 20, "INV-1")))
        Files.writeString(
            mergeFile,
            "entity,group,legacyId,survivor,confirmed\nSales.Invoice,g1,oldshop:bills:1,yes,yes\nSales.Invoice,g1,oldshop:bills:2,no,yes\n",
        )
        mergingRun(host, mapping)

        val report = check(host, mapping)

        val billed = report.sums.single { it.check == "Billed" }
        assertThat(listOf(billed.source, billed.target, billed.difference, billed.merged)).containsExactly("30", "10", "-20", "-20")
    }

    @Test
    fun `a reference to a merged row whose survivor was erased says so`() {
        val host = host()
        write("clients", listOf(company(1, "Acme s.r.o.")))
        write("bills", emptyList())
        mergingRun(host)
        TenantContext.inTenant(TENANT_A) {
            RecordScopes.runAsSystem {
                host.context.getBean(UnitOfWork::class.java).run {
                    host.context
                        .getBean(LoadErasure::class.java)
                        .forget("Sales.Customer", KEY.idOf(TENANT_A, "Sales.Customer", FIRST))
                }
            }
        }
        writeCompanies()
        duplicates(host)
        confirmAll()
        // The merged row is gone from the old data, so it got no tombstone of its own; a bill still names it.
        write("clients", listOf(company(1, "Acme s.r.o."), company(3, "Beta")))

        val result = mergingRun(host)

        assertThat(result.rejected.map { "${it.legacyId} ${it.field} ${it.code}" })
            .containsExactlyInAnyOrder(
                "oldshop:bills:1 customerId Eolent.Load.ReferenceErased",
                "oldshop:bills:2 customerId Eolent.Load.ReferenceErased",
            )
    }

    @Test
    fun `rows that were loaded apart are not merged later and that is listed`() {
        val host = host()
        writeCompanies()
        mergingRun(host)
        duplicates(host)
        confirmAll()

        val run = mergingRun(host)

        assertThat(run.listed.map { "${it.legacyId} ${it.code}" }).containsExactly("$SECOND merge-refused")
        assertThat(listOf(run.entries[0].unchanged, run.entries[0].merged)).containsExactly(3, 0)
        assertThat(companies(host)).containsExactly("C1 INV-1", "C2 INV-2", "C3")
    }

    @Test
    fun `a record that rows were merged into is not deleted when its own row is gone`() {
        val host = host()
        writeCompanies()
        duplicates(host)
        confirmAll()
        mergingRun(host)
        write("clients", listOf(company(2, "ACME, sro")))

        val run = mergingRun(host, deleteGone = true)

        assertThat(run.listed.map { "${it.legacyId} ${it.code}" }).contains("$FIRST gone")
        assertThat(run.deletedGone).isEqualTo(1)
        assertThat(companies(host)).containsExactly("C1 INV-1+INV-2")
    }

    @Test
    fun `what the merge file says is kept and read back and a group needs one survivor`() {
        val host = host()
        writeCompanies()
        // A person renamed the group to something a spreadsheet would run, chose the other row and confirmed; it is kept.
        Files.writeString(
            mergeFile,
            "\uFEFFentity,group,legacyId,survivor,confirmed\r\nSales.Customer,'=1,$FIRST,no,yes\r\nSales.Customer,'=1,$SECOND,yes,Yes\r\n",
        )

        assertThat(duplicates(host)).isEqualTo(LoadDuplicatesResult(1, 0))

        // The file had no names; it has them now.
        assertThat(Files.readAllLines(mergeFile)).containsExactly(
            "entity,group,legacyId,survivor,confirmed,name",
            "Sales.Customer,'=1,$FIRST,no,yes,Acme s.r.o.",
            "Sales.Customer,'=1,$SECOND,yes,Yes,\"ACME, sro\"",
        )
        // A name that a person corrected stays.
        Files.writeString(mergeFile, Files.readString(mergeFile).replace("Acme s.r.o.", "The old Acme"))
        val corrected = Files.readAllLines(mergeFile)
        duplicates(host)
        assertThat(Files.readAllLines(mergeFile)).isEqualTo(corrected)
        mergingRun(host)
        assertThat(companies(host)).containsExactly("C2 INV-1+INV-2", "C3")

        Files.writeString(
            mergeFile,
            "entity,group,legacyId,survivor,confirmed\nSales.Customer,g1,$FIRST,yes,yes\nSales.Customer,g1,$SECOND,yes,yes\n",
        )
        assertThatThrownBy { mergingRun(host) }.isInstanceOf(LoadRefusedException::class.java).hasMessageContaining("2 survivors")
    }
}
