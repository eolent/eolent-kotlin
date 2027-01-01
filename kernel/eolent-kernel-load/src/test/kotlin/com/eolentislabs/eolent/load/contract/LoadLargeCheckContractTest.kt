package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadCheckRequest
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadRead
import com.eolentislabs.eolent.load.LoadReport
import com.eolentislabs.eolent.load.LoadRunnerFactory
import com.eolentislabs.eolent.load.LoadSnapshot
import com.eolentislabs.eolent.load.LoadSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.HexFormat
import java.util.UUID

private const val MANY_RECORDS = 12_000
private const val MANY_MARKS = 11_000
private const val MANY_MERGED = 2_500

/** The check asks the database about many ids at once: more than a page of records, and many marked and merged ones. */
@Suppress("FunctionNaming", "MaxLineLength")
class LoadLargeCheckContractTest : LoadHarness() {
    private fun check(
        host: Host,
        source: LoadSource = FolderLoadSource(folder),
        report: Path? = null,
    ): LoadReport =
        host.context
            .getBean(LoadRunnerFactory::class.java)
            .runner()
            .check(LoadCheckRequest(LoadMapping.parse(CHECKED), source, TENANT_A, reportFolder = report))

    private fun oneBill() = bills(1)[0].also { it["client_id"] = 1 }

    private class MapCopy(
        val hash: String,
        val version: String?,
        val state: String,
    )

    private fun like(
        host: Host,
        entity: String,
    ): MapCopy =
        host
            .sql("select hash, version, state from eolent_load_map where entity = '$entity'") {
                MapCopy(it.getString(1), it.getString(2), it.getString(3))
            }.first()

    private fun row(
        host: Host,
        entity: String,
        legacyId: String,
        record: UUID,
        like: MapCopy,
        state: String = like.state,
    ): List<Any?> {
        val key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(legacyId.toByteArray()))
        return listOf(host.bind(TENANT_A), entity, key, legacyId, host.bind(record), like.hash, like.version, state, true)
    }

    @Test
    fun `a check of more records than a page holds`() {
        val host = host()
        write("clients", clients(5))
        write("bills", listOf(oneBill()))
        run(host, mapping = CHECKED)

        // Bills 2 to 12,000 as the run would have made them, written past it; the last 2,500 old clients are merged into as
        // many records.
        val invoice = host.invoices().single()
        val bills = like(host, "Sales.Invoice")
        val customers = like(host, "Sales.Customer")
        val rows = mutableListOf<List<Any?>>()
        val marks = mutableListOf<List<Any?>>()
        host.read { em ->
            for (i in 2..MANY_RECORDS) {
                val id = UUID.randomUUID()
                em.persist(Invoice(id, invoice.customerId, "INV-$i", invoice.total, invoice.issuedOn, invoice.paidAt))
                rows += row(host, "Sales.Invoice", "oldshop:bills:$i", id, bills)
                if (i <= MANY_MARKS) marks += listOf(host.bind(TENANT_A), "Sales.Invoice", host.bind(id), "defaulted", "number")
                if (i <= MANY_MERGED) {
                    val survivor = UUID.randomUUID()
                    rows += row(host, "Sales.Customer", "oldshop:clients:s$i", survivor, customers)
                    rows += row(host, "Sales.Customer", "oldshop:clients:m$i", survivor, customers, "merged")
                }
            }
        }
        host.insert(
            "insert into eolent_load_map (tenant_id, entity, legacy_key, legacy_id, new_id, hash, version, state, counted) " +
                "values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            rows,
        )
        host.insert("insert into eolent_load_mark (tenant_id, entity, record_id, code, field) values (?, ?, ?, ?, ?)", marks)

        val report = check(host, Repeated(MANY_RECORDS, oneBill()))

        assertThat(report.sums.filter { it.check == "Amounts billed" || it.check == "Billed per month" }.map { it.difference })
            .containsExactly("0", "0")
        assertThat(report.marked).hasSize(MANY_MARKS - 1)
        assertThat(report.marked).allSatisfy { assertThat(it.legacyId).startsWith("oldshop:bills:") }
        assertThat(report.merged).hasSize(MANY_MERGED - 1)
        assertThat(report.merged).allSatisfy { assertThat(it.into).isEqualTo(it.legacyId.replace(":m", ":s")) }
        assertThat(report.samples.filter { it.entity == "Sales.Invoice" }).hasSize(20)
    }

    @Test
    fun `a report says that it holds only if nobody wrote during the check`() {
        val host = host()
        write("clients", clients(2))
        write("bills", listOf(oneBill()))
        run(host, mapping = CHECKED)
        val written = folder.resolve("report")

        val report = check(host, report = written)

        assertThat(report.holdsIf).contains("nobody wrote")
        val json = JsonMapper().readTree(Files.readString(written.resolve("report.json")))
        assertThat(json.get("holdsIf").asString()).isEqualTo(report.holdsIf)
        assertThat(Files.readString(written.resolve("report.html"))).contains(report.holdsIf)
    }

    // Five clients, and as many copies of the one bill as asked for.
    private class Repeated(
        private val bills: Int,
        private val bill: Map<String, Any?>,
    ) : LoadSource,
        LoadSnapshot {
        override val readAt: Instant = Instant.now()

        override fun open(): LoadSnapshot = this

        override fun canWrite(tables: List<String>): Boolean = false

        override fun close() = Unit

        override fun read(
            read: LoadRead,
            row: (List<Any?>) -> Unit,
        ) {
            for (i in 1..(if (read.from == "bills") bills else CLIENTS)) {
                row(
                    read.columns.map {
                        when (it.name) {
                            "id" -> i
                            "no" -> "INV-$i"
                            "issued" -> LocalDate.of(2024, 3, 5)
                            "net" -> BigDecimal("101.50")
                            "tax" -> BigDecimal("0.25")
                            "client_id" -> 1
                            else -> bill[it.name]
                        }
                    },
                )
            }
        }

        private companion object {
            const val CLIENTS = 5
        }
    }
}
