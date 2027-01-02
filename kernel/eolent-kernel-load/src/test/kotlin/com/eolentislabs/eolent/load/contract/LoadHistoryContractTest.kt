package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.loading.LoadErasure
import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadFailedException
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadPlanRequest
import com.eolentislabs.eolent.load.LoadRunnerFactory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.Instant

/** The carried history of hub `spec/load.md` section 7.2 (LT9). */
@Suppress("FunctionNaming")
class LoadHistoryContractTest : LoadHarness() {
    private val mapping =
        MAPPING.trimEnd().removeSuffix("}") +
            """
            , "history": [
              { "entity": "Sales.Invoice", "table": "bills", "from": "bill_log", "key": ["id"], "record": ["bill"],
                "at": "at", "user": "who", "kind": { "column": "action", "map": { "I": "create", "U": "update", "D": "delete" } },
                "changes": [
                  { "field": "number", "old": "was", "new": "is", "confirmed": true, "when": [{ "column": "field", "equals": "number" }] },
                  { "field": "total", "old": "was", "new": "is", "when": [{ "column": "field", "equals": "total" }] },
                  { "field": "paidAt", "new": "is", "when": [{ "column": "field", "equals": "paid" }] },
                  { "field": "customerId", "old": "was", "new": "is", "when": [{ "column": "field", "equals": "client" }] } ] },
              { "entity": "Sales.Customer", "table": "clients", "from": "client_log", "key": ["id"], "record": ["client"],
                "at": "at", "user": "who", "kind": { "column": "action", "map": { "U": "update" } },
                "changes": [
                  { "field": "name", "old": "was_name", "new": "is_name" },
                  { "field": "note", "new": "note", "confirmed": true },
                  { "field": "code", "old": "code_was", "new": "code", "confirmed": true } ] } ] }
            """

    private fun log(
        id: Int,
        bill: Int,
        action: String,
        field: String,
        was: String?,
        now: String?,
        at: String = "2024-03-05T10:00:00",
    ): Map<String, Any?> =
        mapOf("id" to id, "bill" to bill, "at" to at, "who" to 7, "action" to action, "field" to field, "was" to was, "is" to now)

    private fun clientLog(
        id: Int,
        client: Int,
    ): Map<String, Any?> =
        mapOf(
            "id" to id,
            "client" to client,
            "at" to "2024-03-05T11:00:00",
            "who" to "petr.svoboda@old.invalid",
            "action" to "U",
            "was_name" to "Jana Old",
            "is_name" to "Jana New",
            "note" to "a secret note",
            "code_was" to "A1",
            "code" to "A2",
        )

    private fun writeData() {
        writeSample()
        write(
            "bill_log",
            listOf(
                log(1, 1, "I", "number", null, "INV-1"),
                log(2, 1, "U", "total", "100.00", "101.75"),
                log(3, 2, "U", "paid", null, "2024-03-06T10:00:00"),
                log(4, 2, "U", "client", "1", "2"),
                log(5, 1, "D", "total", "ask Jana", null),
                log(6, 999, "U", "total", "1", "2"),
                log(7, 1, "X", "total", "1", "2"),
                log(8, 1, "U", "total", "1", "2", at = "at some time"),
            ),
        )
        write("client_log", listOf(clientLog(1, 3), clientLog(2, 4)))
    }

    private fun entries(host: Host): List<JsonNode> =
        host
            .events()
            .map { it.get("data") }
            .filter { it.get("actor")?.get("x-source") != null && it.get("action")?.asString() != "load" }

    private fun changes(entry: JsonNode): Map<String, JsonNode> =
        entry
            .get("changes")
            .values()
            .associateBy { it.get("path").asString() }

    @Test
    fun `old changes become audit entries with the old times and without personal data`() {
        writeData()
        val host = host()

        val result = run(host, mapping = mapping)

        val (bills, clients) = result.history
        assertThat(listOf(bills.read, bills.written, bills.notLoaded, bills.rejected)).containsExactly(8, 5, 1, 2)
        assertThat(listOf(clients.read, clients.written)).containsExactly(2, 2)
        assertThat(result.rejected.map { it.legacyId to it.field })
            .contains("oldshop:bill_log:7" to "action", "oldshop:bill_log:8" to "at")

        val entries = entries(host)
        assertThat(entries).hasSize(7)
        val firstId = KEY.idOf(TENANT_A, "history:Sales.Invoice", "oldshop:bill_log:1").toString()
        val first = entries.single { it.get("id").asString() == firstId }
        assertThat(first.get("actor").get("type").asString()).isEqualTo("system")
        assertThat(first.get("actor").get("x-component").asString()).isEqualTo("load")
        assertThat(first.get("actor").get("x-source").asString()).isEqualTo("oldshop")
        assertThat(first.get("actor").get("x-sourceUserId").asString()).isEqualTo("7")
        assertThat(first.get("kind").asString()).isEqualTo("create")
        // Sao Paulo is three hours behind.
        assertThat(Instant.parse(first.get("occurredAt").asString())).isEqualTo(Instant.parse("2024-03-05T13:00:00Z"))
        assertThat(first.get("resource").get("id").asString())
            .isEqualTo(KEY.idOf(TENANT_A, "Sales.Invoice", "oldshop:bills:1").toString())
        assertThat(changes(first).getValue("/number").get("new").asString()).isEqualTo("INV-1")

        fun entry(
            from: String,
            number: Int,
        ): JsonNode {
            val entity = if (from == "bill_log") "Sales.Invoice" else "Sales.Customer"
            val id = KEY.idOf(TENANT_A, "history:$entity", "oldshop:$from:$number").toString()
            return entries.single { it.get("id").asString() == id }
        }
        assertThat(changes(entry("bill_log", 2)).getValue("/total").get("new").decimalValue()).isEqualByComparingTo("101.75")
        assertThat(Instant.parse(changes(entry("bill_log", 3)).getValue("/paidAt").get("new").asString()))
            .isEqualTo(Instant.parse("2024-03-06T13:00:00Z"))
        assertThat(changes(entry("bill_log", 4)).getValue("/customerId").get("redacted").asBoolean()).isTrue()
        // A value that cannot be read as the field is not carried.
        assertThat(changes(entry("bill_log", 5)).getValue("/total").get("redacted").asBoolean()).isTrue()

        val client = entry("client_log", 1)
        assertThat(client.get("actor").get("x-sourceUserId")).isNull()
        assertThat(changes(client).getValue("/name").get("redacted").asBoolean()).isTrue()
        assertThat(changes(client).getValue("/note").get("redacted").asBoolean()).isTrue()
        assertThat(changes(client).getValue("/code").get("old").asString()).isEqualTo("A1")
        assertThat(changes(client).getValue("/code").get("new").asString()).isEqualTo("A2")
        assertThat(entries.joinToString()).doesNotContain("Jana", "petr.svoboda", "a secret note")

        val again = run(host, mapping = mapping)

        assertThat(listOf(again.history[0].written, again.history[0].unchanged)).containsExactly(0, 5)
        assertThat(listOf(again.history[1].written, again.history[1].unchanged)).containsExactly(0, 2)
        assertThat(entries(host)).hasSize(7)
    }

    @Test
    fun `the history of an erased or deleted record is not carried`() {
        writeData()
        val host = host()
        run(host)
        host.execute("delete from sales_invoice where number = 'INV-1'")
        val erased = KEY.idOf(TENANT_A, "Sales.Customer", "oldshop:clients:3")
        host.read { host.context.getBean(LoadErasure::class.java).forget("Sales.Customer", erased) }

        val (bills, clients) = run(host, mapping = mapping).history

        assertThat(listOf(bills.deleted, bills.written)).containsExactly(3, 2)
        assertThat(listOf(clients.erased, clients.written)).containsExactly(1, 1)
    }

    @Test
    fun `a change older than the retention period is listed and not written`() {
        writeData()
        val host = host()

        val result = run(host, mapping = mapping, retention = Duration.ofDays(1))

        assertThat(listOf(result.history[0].expired, result.history[0].written)).containsExactly(5, 0)
        assertThat(result.listed.count { it.code == "expired-history" }).isEqualTo(7)
        assertThat(entries(host)).isEmpty()
    }

    @Test
    fun `a plan lists the fields whose values would be carried and writes nothing`() {
        writeData()
        val host = host()

        val plan =
            host.context
                .getBean(LoadRunnerFactory::class.java)
                .runner()
                .plan(LoadPlanRequest(LoadMapping.parse(mapping), FolderLoadSource(folder), TENANT_A, key = KEY))

        assertThat(plan.problems).isEmpty()
        assertThat(plan.history.map { it.values }).containsExactly(listOf("number", "total", "paidAt"), listOf("code"))
        assertThat(plan.history.map { it.redacted }).containsExactly(listOf("customerId"), listOf("name", "note"))
        assertThat(plan.history[0].rejected).isEqualTo(2)
        assertThat(host.events()).isEmpty()
    }

    @Test
    fun `a commit of history whose answer was lost publishes each change once`() {
        writeData()
        val host = host(extra = listOf(LosingCommits::class.java))
        run(host)
        LostAnswer.lost.set(0)
        LostAnswer.armed.set(true)

        assertThatThrownBy { run(host, mapping = mapping) }.isInstanceOf(LoadFailedException::class.java)
        assertThat(LostAnswer.lost.get()).isEqualTo(1)
        val (bills, clients) = run(host, mapping = mapping).history

        assertThat(listOf(bills.written, bills.unchanged)).containsExactly(0, 5)
        assertThat(clients.written).isEqualTo(2)
        assertThat(entries(host)).hasSize(7)
    }
}
