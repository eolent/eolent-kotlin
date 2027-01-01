package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.load.LoadCheckRequest
import com.eolentislabs.eolent.load.LoadDuplicatesRequest
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadPlanRequest
import com.eolentislabs.eolent.load.LoadRefusedException
import com.eolentislabs.eolent.load.LoadRequest
import com.eolentislabs.eolent.load.LoadResult
import com.eolentislabs.eolent.load.LoadRunnerFactory
import com.eolentislabs.eolent.load.PostgreSqlLoadSource
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.lang.management.ManagementFactory
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.io.path.Path

private val MEASURED =
    """
    { "mappingVersion": "1", "source": "oldshop", "timeZone": "America/Sao_Paulo",
      "users": { "from": "staff", "key": "id", "email": "email" },
      "series": [{ "shape": "INV-{n}", "fields": [{ "entity": "Sales.Invoice", "field": "number" }] }],
      "merge": [{ "entity": "Sales.Customer", "by": [{ "field": "name", "compare": "lettersAndDigits" }] }],
      "entities": [
        { "target": "Sales.Customer", "from": "clients", "key": ["id"], "fields": { "code": { "column": "code" }, "name": { "join": ["first", "last"] }, "sellerId": { "user": "seller" } } },
        { "target": "Sales.Invoice", "from": "bills", "key": ["id"],
          "fields": { "customerId": { "ref": "Sales.Customer", "column": "client_id" }, "number": { "column": "no" }, "total": { "column": "total" }, "issuedOn": { "column": "issued" }, "paidAt": { "column": "paid" }, "sellerId": { "user": "seller" } } }
      ],
      "checks": [
        { "id": "Customers", "kind": "count", "table": "clients", "target": { "entity": "Sales.Customer" } },
        { "id": "Invoices", "kind": "count", "table": "bills", "target": { "entity": "Sales.Invoice" } },
        { "id": "Billed per month", "kind": "sum", "table": "bills", "columns": ["total"], "by": "month(issued)", "target": { "entity": "Sales.Invoice", "field": "total", "by": "issuedOn" } }
      ] }
    """.trimIndent()

private const val USERS = 50

/**
 * Time and memory of the commands over a large old database, each run for real (tools/measure-load.sh). A tenth as many
 * customers as invoices, fifty users, a series for the invoice numbers, four invoices in five paid.
 */
@Suppress("FunctionNaming", "MaxLineLength")
@EnabledIfEnvironmentVariable(named = "EOLENT_MEASURE_ROWS", matches = "\\d+")
class LoadMeasureTest : LoadHarness() {
    private val output = File(System.getenv("EOLENT_MEASURE_OUTPUT") ?: "measure-load.txt")

    private fun say(line: String) = output.appendText(line + "\n")

    @Test
    fun `a large load is measured`() {
        assumeFalse(LoadDatabase.isMySql)
        val invoices = System.getenv("EOLENT_MEASURE_ROWS").toInt()
        val customers = maxOf(1, invoices / 10)
        val old = oldDatabase(customers, invoices)
        say("$customers customers, $invoices invoices, heap at most ${Runtime.getRuntime().maxMemory() shr 20} MB")
        val host = host()
        val users = host.context.getBean(Users::class.java)
        for (i in 1..USERS) users.all.add(Triple(TENANT_A, UUID.randomUUID(), "user$i@example.com"))

        val mapping = LoadMapping.parse(MEASURED)
        val source = PostgreSqlLoadSource(old)
        val usersFile = Path(folder.toString(), "users.csv")
        val mergeFile = Path(folder.toString(), "merge.csv")
        val runner = host.context.getBean(LoadRunnerFactory::class.java).runner()

        fun load(overwrite: Set<String> = emptySet()): String {
            val result: LoadResult =
                runner.run(
                    LoadRequest(
                        mapping,
                        source,
                        TENANT_A,
                        KEY,
                        usersFile = usersFile,
                        mergeFile = mergeFile,
                        overwrite = overwrite,
                        confirm = { false },
                    ),
                )
            return result.entries.joinToString {
                "${it.entity} ${it.read} read ${it.created} created ${it.unchanged} unchanged ${it.rejected} rejected"
            }
        }

        measured("plan") {
            val plan = runner.plan(LoadPlanRequest(mapping, source, TENANT_A, usersFile, mergeFile))
            "${plan.entries.sumOf { it.read }} read, ${plan.rejected.size} rejected, ${plan.problems.size} problems"
        }
        measured("first run") { load() }
        measured("second run") { load() }
        measured("check") {
            runner.check(LoadCheckRequest(mapping, source, TENANT_A, reportFolder = Path(folder.toString(), "report"))).verdict
        }
        measured("duplicates") { "${runner.duplicates(LoadDuplicatesRequest(mapping, source, TENANT_A, mergeFile)).groups} groups" }

        // A person changes one customer in a hundred; the run counts them, asks, and here is told no.
        host.execute("update sales_customer set version = version + 1 where right(code, 2) = '00'")
        measured("counting pass of a run with overwrite") {
            try {
                load(setOf("Sales.Customer"))
                "nothing to confirm"
            } catch (refused: LoadRefusedException) {
                refused.message.orEmpty()
            }
        }
    }

    private fun oldDatabase(
        customers: Int,
        invoices: Int,
    ): String {
        val database = LoadDatabase.create()
        DriverManager.getConnection(database, LoadDatabase.user, LoadDatabase.password).use { connection ->
            connection.createStatement().use { statement ->
                listOf(
                    "create table staff (id int primary key, email text)",
                    "create table clients (id int primary key, code text, first text, last text, seller int)",
                    "create table bills (id int primary key, client_id int, no text, total numeric(12,2), issued date, paid timestamp, seller int)",
                    "insert into staff select i, 'user' || i || '@example.com' from generate_series(1, $USERS) i",
                    "insert into clients select i, 'C' || lpad(i::text, 8, '0'), 'Jana', 'Novakova-' || case when i % 1000 = 0 then i - 1 else i end, 1 + i % $USERS from generate_series(1, $customers) i",
                    "insert into bills select i, 1 + i % $customers, 'INV-' || i, (i % 9000) + 0.50, date '2020-01-01' + i % 1800, case when i % 5 <> 0 then date '2020-01-15' + i % 1800 + time '10:00' end, 1 + i % $USERS from generate_series(1, $invoices) i",
                    "analyze",
                ).forEach(statement::execute)
            }
        }
        val separator = if ('?' in database) "&" else "?"
        return "$database${separator}user=${LoadDatabase.user}&password=${LoadDatabase.password}"
    }

    // The memory of the whole test process, the application and the test runner with it: what the heap holds, garbage
    // not yet collected with it, and what the system gives the process.
    @Suppress("ExplicitGarbageCollectionCall")
    private fun measured(
        what: String,
        work: () -> String,
    ) {
        System.gc()
        val before = resident()
        var peak = before
        var heap = used()

        val done = AtomicBoolean()
        val watch =
            thread {
                while (!done.get()) {
                    peak = maxOf(peak, resident())
                    heap = maxOf(heap, used())
                    Thread.sleep(SAMPLE_MILLIS)
                }
            }
        val process = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        val cpu = process.processCpuTime
        val started = System.nanoTime()
        val outcome =
            try {
                work()
            } finally {
                done.set(true)
                watch.join()
            }
        val seconds = (System.nanoTime() - started) / NANOS
        val spent = (process.processCpuTime - cpu) / NANOS
        say(
            "%s: %.1f s (%.1f s of processor), process %d MB before, %d MB at its peak, heap %d MB at its peak (%s)"
                .format(java.util.Locale.ROOT, what, seconds, spent, before, peak, heap, outcome),
        )
    }

    private fun used(): Long = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used shr 20

    private fun resident(): Long {
        val process = ProcessBuilder("ps", "-o", "rss=", "-p", ProcessHandle.current().pid().toString()).start()
        val text =
            process.inputStream
                .bufferedReader()
                .readText()
                .trim()
        process.waitFor()
        return (text.toLongOrNull() ?: 0) shr 10
    }

    private companion object {
        const val SAMPLE_MILLIS = 200L
        const val NANOS = 1e9
    }
}
