package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.load.EolentLoadConfiguration
import com.eolentislabs.eolent.load.LoadFailedException
import com.eolentislabs.eolent.load.LoadKey
import com.eolentislabs.eolent.load.LoadRefusedException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.math.BigDecimal
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture

/** The load of old data (hub spec/load.md) on a real database: what is written, what is refused, going on after a stop, and the silence. */
@ExtendWith(OutputCaptureExtension::class)
@Suppress("FunctionNaming")
class LoadContractTest : LoadHarness() {
    @Test
    fun `a run writes the records with derived ids and values as the mapping says`() {
        val host = host()
        writeSample()

        val result = run(host)

        assertThat(result.rejected).isEmpty()
        assertThat(result.entries.map { it.entity }).containsExactly("Sales.Customer", "Sales.Invoice")
        assertThat(result.entries.map { it.created }).containsExactly(CUSTOMERS, INVOICES)
        val customer = host.customers().single { it.code == "C002" }
        val invoice = host.invoices().single { it.number == "INV-1" }
        assertThat(customer.id).isEqualTo(KEY.idOf(TENANT_A, "Sales.Customer", "oldshop:clients:2"))
        assertThat(invoice.customerId).isEqualTo(customer.id)
        // The invoices' create changed the customer after it was loaded, and the map follows that write.
        assertThat(host.mapVersion("oldshop:clients:2")).isEqualTo(customer.version.toString())
        assertThat(customer.version).isPositive()
        assertThat(customer.name).isEqualTo("Jana Novakova-2")
        assertThat(customer.note).isNull()
        assertThat(invoice.total).isEqualByComparingTo(BigDecimal("101.75"))
        // Read in the zone of the mapping.
        assertThat(invoice.paidAt).isEqualTo(Instant.parse("2024-03-06T13:00:00Z"))
    }

    @Test
    fun `nothing leaves the process and the audit log gets one entry per entity`() {
        val host = host()
        writeSample()

        run(host)

        assertThat(host.count("eolent_mail_message")).isZero()
        assertThat(host.count("eolent_job_run")).isZero()
        assertThat(host.count("eolent_job_active")).isZero()
        val events = host.events()
        assertThat(events.map { it.get("type").asString() }).containsOnly("audit.entry.recorded").hasSize(2)
        for (entry in events.map { it.get("data") }) {
            assertThat(entry.get("kind").asString()).isEqualTo("action")
            assertThat(entry.get("actor").get("x-component").asString()).isEqualTo("load")
            assertThat(entry.get("actor").get("type").asString()).isEqualTo("system")
            assertThat(entry.get("resource").has("id")).isFalse()
        }
        assertThat(host.counted("Sales.Customer")).isEqualTo(CUSTOMERS)
        assertThat(host.counted("Sales.Invoice")).isEqualTo(INVOICES)
        // A write that keeps data right has run, and so has the rebuild step, once.
        assertThat(host.customers().sumOf { it.invoiceTotal }).isPositive()
        assertThat(host.switches.rebuilt).isEqualTo(1)

        // The scope is closed: the same create sends again.
        assertThat(LoadScope.isActive).isFalse()
        TenantContext.inTenant(TENANT_A) { host.sales.createCustomer(CreateCustomer("NEW", "Typed by hand")) }
        assertThat(host.count("eolent_mail_message")).isEqualTo(1)
        assertThat(host.count("eolent_job_run")).isEqualTo(1)
        assertThat(host.events().map { it.get("type").asString() }).contains("sales.customer.created")
    }

    @ParameterizedTest
    @ValueSource(strings = ["C013", "INV-7"])
    fun `a run that is stopped inside a batch and run again ends as one that was not`(stopAt: String) {
        val whole = host()
        val stopped = host()
        writeSample()
        run(whole)
        stopped.switches.before = { code -> check(code != stopAt) { "the process stops with Jana in its message" } }

        assertThatThrownBy { run(stopped) }
            .isInstanceOf(LoadFailedException::class.java)
            .hasNoCause()
            .satisfies({ assertThat(it.stackTraceToString()).doesNotContain("Jana") })
        assertThat(LoadScope.isActive).isFalse()
        assertThat(stopped.state()).isNotEqualTo(whole.state())

        stopped.switches.before = null
        val result = run(stopped)

        assertThat(result.rejected).isEmpty()
        assertThat(result.entries).anyMatch { it.unchanged > 0 }
        assertThat(stopped.state()).isEqualTo(whole.state())
        assertThat(stopped.counted("Sales.Customer")).isEqualTo(CUSTOMERS)
        assertThat(stopped.counted("Sales.Invoice")).isEqualTo(INVOICES)
    }

    // A connection that is gone, and a server that shuts down: neither says that it did not commit.
    @ParameterizedTest
    @ValueSource(strings = ["08006", "57P01"])
    fun `a batch whose commit arrived before its answer was lost is not written again`(state: String) {
        val whole = host()
        val cut = host(extra = listOf(LosingCommits::class.java))
        writeSample()
        run(whole)
        var creates = 0
        // The commit of the second batch.
        cut.switches.before = { _ -> if (++creates == 11) LostAnswer.armed.set(true) }
        LostAnswer.lost.set(0)
        LostAnswer.state = state

        assertThatThrownBy { run(cut) }.isInstanceOf(LoadFailedException::class.java)

        assertThat(LostAnswer.lost.get()).isEqualTo(1)
        cut.switches.before = null
        val result = run(cut)
        assertThat(result.rejected).isEmpty()
        assertThat(result.entries.first().created).isEqualTo(CUSTOMERS - 20)
        assertThat(cut.state()).isEqualTo(whole.state())
        assertThat(cut.counted("Sales.Customer")).isEqualTo(CUSTOMERS)
        assertThat(cut.counted("Sales.Invoice")).isEqualTo(INVOICES)
    }

    @Test
    fun `a cancelled run goes on and an emptied database gets the same ids`() {
        val host = host()
        val empty = host()
        writeSample()
        host.switches.before = { code -> if (code == "C015") Thread.currentThread().interrupt() }
        assertThatThrownBy { run(host) }.isInstanceOf(InterruptedException::class.java)
        host.switches.before = null

        run(host)
        run(empty)

        assertThat(host.state()).isEqualTo(empty.state())
    }

    @Test
    fun `a second run writes nothing and lists a changed row`() {
        val host = host(properties = mapOf("sales.updates" to "false"))
        writeSample()
        run(host)
        val first = host.state()
        val events = host.events().size

        val again = run(host)
        assertThat(again.entries[0].created).isZero()
        assertThat(again.entries[0].unchanged).isEqualTo(CUSTOMERS)
        assertThat(again.listed).noneMatch { it.code == "not-updatable" }

        val clients = clients()
        clients[3]["last"] = "Changed"
        clients.add(clients[0].toMutableMap().apply { putAll(mapOf("id" to 900, "code" to "C900")) })
        write("clients", clients)
        val changed = run(host)

        // The customer of row 4 has invoices, whose create changed it: the load follows that write, so it is not "kept".
        assertThat(changed.listed.single { it.code == "not-updatable" }.legacyId).isEqualTo("oldshop:clients:4")
        assertThat(changed.entries[0].created).isEqualTo(1)
        assertThat(changed.entries[0].kept).isEqualTo(1)
        assertThat(changed.entries[0].unchanged).isEqualTo(CUSTOMERS - 1)
        assertThat(host.state()).hasSize(first.size + 2).noneMatch { "Changed" in it }
        assertThat(host.events()).hasSize(events + 1)
        assertThat(host.counted("Sales.Customer")).isEqualTo(CUSTOMERS + 1)
    }

    @Test
    fun `a bad row is rejected alone with its reason and no value reaches a log`(output: CapturedOutput) {
        val host = host()
        val clients = clients(8)
        clients[1]["code"] = "C001" // a unique rule, inside the batch
        clients[2]["first"] = null
        clients[2]["last"] = null // a required value
        clients[3]["code"] = "SECRET-CODE-TOO-LONG-FOR-THE-COLUMN" // the database refuses
        clients[5]["id"] = 5 // two rows with one key
        write("clients", clients)
        val bills = bills(6)
        bills[0]["client_id"] = 4 // the reference was rejected
        bills[1]["client_id"] = 1
        bills[1]["net"] = BigDecimal("0.005") // more places than the column keeps
        bills[2]["issued"] = "no date SECRET-DATE" // a wrong type
        bills[3]["client_id"] = null // a required reference
        bills[4]["client_id"] = 1
        bills[5]["client_id"] = 1
        write("bills", bills)
        val before = output.all.length

        val result = run(host)

        assertThat(result.rejected.map { "${it.entity} ${it.legacyId} ${it.field ?: "-"} ${it.code}" }.sorted())
            .containsExactly(
                "Sales.Customer oldshop:clients:2 - Eolent.Validation.Duplicate",
                "Sales.Customer oldshop:clients:3 name Eolent.Validation.Required",
                "Sales.Customer oldshop:clients:4 - Eolent.Validation.Invalid",
                "Sales.Customer oldshop:clients:5 - Eolent.Validation.Duplicate",
                "Sales.Invoice oldshop:bills:1 customerId Eolent.Validation.UnknownValue",
                "Sales.Invoice oldshop:bills:2 total Eolent.Validation.Invalid",
                "Sales.Invoice oldshop:bills:3 issuedOn Eolent.Validation.Invalid",
                "Sales.Invoice oldshop:bills:4 customerId Eolent.Validation.Required",
            )
        // Customers 1, 7 and 8; the two rows with the key 5 count as two.
        assertThat(result.entries[0].let { listOf(it.read, it.created, it.rejected) }).containsExactly(8, 3, 5)
        assertThat(result.entries[1].let { listOf(it.read, it.created, it.rejected) }).containsExactly(6, 2, 4)
        assertThat(host.count("sales_customer")).isEqualTo(3)
        assertThat(host.count("sales_invoice")).isEqualTo(2)
        assertThat(host.count("eolent_load_map")).isEqualTo(5)
        assertThat(host.count("eolent_mail_message")).isZero()
        assertThat(host.counted("Sales.Customer")).isEqualTo(3)

        val written = output.all.substring(before)
        assertThat(written).contains("com.eolentislabs.eolent.load")
        for (secret in listOf("Jana", "Novakova", "SECRET", "C001", "oldshop:", KEY_TEXT, LoadDatabase.password + "@", host.url)) {
            assertThat(written).doesNotContainIgnoringCase(secret)
        }
        assertThat(result.rejected.joinToString()).doesNotContain("oldshop")
    }

    @Test
    fun `a folder may hold a JSON field as an object or as its text`() {
        val host = host()
        val clients = clients(4)
        clients[0]["data"] = mapOf("colour" to "red", "sizes" to listOf(1, 2))
        clients[1]["data"] = """{ "colour" : "blue" }"""
        clients[2]["data"] = listOf(1)
        // An object is for a JSON field only.
        clients[3]["note"] = mapOf("a" to 1)
        write("clients", clients)
        write("bills", emptyList())
        val note = "\"note\": { \"column\": \"note\" }"

        val result = run(host, mapping = MAPPING.replace(note, "$note, \"profile\": { \"column\": \"data\" }"))

        assertThat(result.rejected.map { "${it.legacyId} ${it.field} ${it.code}" }.sorted())
            .containsExactly("oldshop:clients:3 profile Eolent.Validation.Invalid", "oldshop:clients:4 note Eolent.Validation.Invalid")
        // The order of members is the database's to keep or not: the values are compared.
        assertThat(host.customers().sortedBy { it.code }.map { it.profile })
            .containsExactly(JsonField.parse("""{"colour":"red","sizes":[1,2]}"""), JsonField.parse("""{"colour":"blue"}"""))
    }

    @Test
    fun `a row that the writer leaves out is listed, writes nothing and is asked again`() {
        val host = host()
        write("clients", clients())
        val bills = bills(4)
        bills.take(2).forEach {
            it["net"] = 0
            it["tax"] = "0"
        }
        write("bills", bills)

        val first = run(host)
        val second = run(host)

        for (result in listOf(first, second)) {
            assertThat(result.listed.map { "${it.legacyId} ${it.code}" }).containsExactly("oldshop:bills:1 Sales.Invoices.NothingToBill")
            assertThat(result.rejected.map { it.code }).containsExactly("Sales.Invoices.Empty")
            assertThat(result.entries[1].leftOut).isEqualTo(1)
        }
        assertThat(listOf(first.entries[1].created, second.entries[1].unchanged)).containsExactly(2, 2)
        assertThat(host.count("sales_invoice")).isEqualTo(2)
    }

    @Test
    fun `a load writes into its tenant only and refers to nothing of another`() {
        val host = host()
        writeSample()
        run(host, TENANT_A)
        val a = host.state(TENANT_A)

        // Tenant B has the invoices but not the customers they point to: the map of A is not its map.
        write("clients", emptyList())
        val without = run(host, TENANT_B)
        assertThat(without.rejected).hasSize(INVOICES).allMatch { it.code == "Eolent.Validation.UnknownValue" }
        assertThat(host.state(TENANT_B)).isEmpty()

        writeSample()
        run(host, TENANT_B)

        assertThat(host.state(TENANT_A)).isEqualTo(a)
        assertThat(host.state(TENANT_B)).hasSameSizeAs(a).doesNotContainAnyElementsOf(a)
    }

    @Test
    fun `a run with another key into a loaded database is refused and the key is not stored`() {
        val host = host()
        writeSample()
        run(host)
        val state = host.state()

        val other = LoadKey.fromBase64(Base64.getEncoder().encodeToString(ByteArray(32)))
        assertThatThrownBy { run(host, key = other) }.isInstanceOf(LoadRefusedException::class.java)
        assertThatThrownBy { run(host, TENANT_B, other) }.isInstanceOf(LoadRefusedException::class.java)

        assertThat(host.state()).isEqualTo(state)
        assertThat(host.state(TENANT_B)).isEmpty()
        assertThat(host.column("select fingerprint from eolent_load_key", String::class.java)).containsExactly(KEY.fingerprint)
        assertThat(KEY.toString()).isEqualTo("LoadKey")
    }

    @Test
    fun `a second run on the tenant is refused while one works`() {
        val host = host()
        val second = host(host.url)
        writeSample()
        var refused: Throwable? = null
        var asked = false
        host.switches.before = {
            if (!asked) {
                asked = true
                // A thread of its own, as another process would be: it has no load scope and no tenant of this one.
                refused = CompletableFuture.supplyAsync { runCatching { run(second) }.exceptionOrNull() }.join()
            }
        }

        run(host)

        assertThat(refused).isInstanceOf(LoadRefusedException::class.java)
        // The lock is given up with the run.
        run(second)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a create that does not take the id or assigns a number stops the run`(ownId: Boolean) {
        val host = host()
        writeSample()
        host.switches.ownId = ownId
        host.switches.assignNumber = !ownId

        assertThatThrownBy { run(host) }.isInstanceOfAny(LoadRefusedException::class.java, LoadFailedException::class.java)
        assertThat(host.state()).isEmpty()
    }

    @Test
    fun `a web application refuses to start with a load in it`() {
        val host = host()
        val settings =
            listOf(
                "--spring.datasource.url=${host.url}",
                "--spring.datasource.username=${LoadDatabase.user}",
                "--spring.datasource.password=${LoadDatabase.password}",
                "--spring.flyway.enabled=false",
                "--server.port=0",
            )

        assertThatThrownBy {
            SpringApplicationBuilder(SalesApp::class.java, EolentLoadConfiguration::class.java).run(*settings.toTypedArray()).close()
        }.hasStackTraceContaining("A web application does not load old data")
    }

    @Test
    fun `a host that runs its migrations separately does not start without the kernel's tables`() {
        val separately = mapOf("eolent.data.migrate" to "false")

        assertThatThrownBy { host(properties = separately) }
            .hasStackTraceContaining("The table eolent_load_mark is missing")

        val migrated = host()
        migrated.close()
        host(migrated.url, separately)
    }
}
