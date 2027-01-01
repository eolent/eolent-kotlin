package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.loading.LoadErasure
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadCheckRequest
import com.eolentislabs.eolent.load.LoadConfirmation
import com.eolentislabs.eolent.load.LoadEntryResult
import com.eolentislabs.eolent.load.LoadFailedException
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadRead
import com.eolentislabs.eolent.load.LoadRefusedException
import com.eolentislabs.eolent.load.LoadResult
import com.eolentislabs.eolent.load.LoadRunnerFactory
import com.eolentislabs.eolent.load.LoadSnapshot
import com.eolentislabs.eolent.load.LoadSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import kotlin.concurrent.thread

internal val PEOPLE =
    """
    { "mappingVersion": "1", "source": "oldshop", "timeZone": "UTC",
      "entities": [
        { "target": "Sales.Customer", "from": "clients", "key": ["id"], "later": ["referredById"],
          "fields": { "code": { "column": "code" }, "name": { "column": "last" }, "referredById": { "ref": "Sales.Customer", "column": "referrer" } } },
        { "target": "Sales.Deal", "from": "deals", "key": ["id"], "fields": { "title": { "column": "title" } } }
      ] }
    """.trimIndent()

internal val PROJECTS =
    """
    { "mappingVersion": "1", "source": "oldshop", "timeZone": "UTC",
      "entities": [{ "target": "Sales.Project", "from": "projects", "key": ["id"], "fields": { "title": { "column": "title" } } }] }
    """.trimIndent()

// Only projects that are not closed are read and kept.
private val OPEN_PROJECTS =
    PROJECTS.replace(""""key": ["id"],""", """"key": ["id"], "where": [{ "column": "state", "equals": "open" }],""")

/** The second run (hub `spec/load.md` section 9) and the fields of `later`. */
@Suppress("FunctionNaming", "MaxLineLength", "LargeClass")
class LoadSecondRunContractTest : LoadHarness() {
    private fun person(
        id: Int,
        name: String = "old-$id",
        referrer: Int? = null,
    ): Map<String, Any?> = mapOf("id" to id, "code" to "P$id", "last" to name, "referrer" to referrer)

    private fun old(
        id: Int,
        title: String,
    ): Map<String, Any?> = mapOf("id" to id, "title" to title)

    private fun change(
        host: Host,
        work: () -> Unit,
    ) = TenantContext.inTenant(TENANT_A) {
        RecordScopes.runAsSystem { host.context.getBean(UnitOfWork::class.java).run { work() } }
    }

    private fun customer(
        host: Host,
        code: String,
    ): Customer = host.customers().single { it.code == code }

    private fun rename(
        host: Host,
        code: String,
        name: String,
    ) {
        val id = customer(host, code).id
        change(host) { host.entities.find(Customer::class.java, id).name = name }
    }

    private fun idOf(
        entity: String,
        legacyId: String,
    ): UUID = KEY.idOf(TENANT_A, entity, legacyId)

    /** A save of another process: its own connection, outside the transaction and the scope of the load. */
    private fun elsewhere(
        host: Host,
        statement: String,
        id: UUID,
    ) = thread { assertThat(host.update(statement, id)).isOne() }.join()

    private fun names(host: Host): List<String> {
        val all = host.customers()
        val codes = all.associate { it.id to it.code }
        return all.map { "${it.code} ${it.name} ${it.referredById?.let { by -> codes[by] ?: "gone" }.orEmpty()}".trimEnd() }.sorted()
    }

    // The customers whose map row does not hold the version that the record has now.
    private fun behind(host: Host): List<String> {
        val versions = host.customers().associate { it.id to it.version.toString() }
        return host
            .sql(
                "select legacy_id, new_id, version from eolent_load_map",
            ) { Triple(it.getString(1), host.uuid(it.getObject(2)), it.getString(3)) }
            .filter { (_, id, version) -> versions[id] != null && versions[id] != version }
            .map { it.first }
            .sorted()
    }

    private fun listed(result: LoadResult): List<String> =
        result.listed.map { "${it.legacyId.removePrefix("oldshop:")} ${it.code}${if (it.conflict) " conflict" else ""}" }.sorted()

    private fun counts(result: LoadEntryResult): List<Int> =
        with(result) {
            assertThat(created + updated + unchanged + kept + rejected + leftOut + deleted + erased).isEqualTo(read)
            listOf(read, created, updated, unchanged, kept, deleted, erased)
        }

    private fun audited(
        host: Host,
        kind: String,
    ): Int = host.events().count { it.get("data").get("kind")?.asString() == kind }

    private fun marks(host: Host): List<String> = host.column("select code from eolent_load_mark", String::class.java)

    @ParameterizedTest
    @ValueSource(ints = [2, 500])
    fun `a second run does what each row of the table says`(batchSize: Int) {
        val host = host()
        // 1 changed old; 2 changed here; 3 both; 4 deleted here; 5 erased here; 6 gone; 7 gone and changed here; 8 nothing.
        write("clients", (1..8).map { person(it) })
        write("deals", listOf(old(1, "one"), old(2, "two")))
        run(host, mapping = PEOPLE, batchSize = batchSize)
        rename(host, "P2", "person-2")
        rename(host, "P3", "person-3")
        rename(host, "P7", "person-7")
        val deleted = customer(host, "P4").id
        change(host) { host.entities.remove(host.entities.find(Customer::class.java, deleted)) }
        val erased = customer(host, "P5").id
        change(host) {
            host.context.getBean(LoadErasure::class.java).forget("Sales.Customer", erased)
            host.entities.remove(host.entities.find(Customer::class.java, erased))
        }
        write("clients", listOf(person(1, "new-1"), person(2), person(3, "new-3"), person(4, "new-4"), person(5, "new-5"), person(8)))
        write("deals", listOf(old(1, "one, changed")))

        val result = run(host, mapping = PEOPLE, batchSize = batchSize)

        assertThat(counts(result.entries[0])).containsExactly(6, 0, 1, 1, 2, 1, 1)
        assertThat(listed(result))
            .containsExactly(
                "clients:2 kept",
                "clients:3 kept conflict",
                "clients:4 deleted",
                "clients:5 erased",
                "clients:6 gone",
                "clients:7 gone",
                "deals:1 not-updatable",
                "deals:2 gone",
            )
        assertThat(names(host)).containsExactly("P1 new-1", "P2 person-2", "P3 person-3", "P6 old-6", "P7 person-7", "P8 old-8")
        assertThat(behind(host)).containsExactly("oldshop:clients:2", "oldshop:clients:3", "oldshop:clients:7")

        // Nothing is overwritten or deleted without a confirmation that names the numbers.
        val before = host.state()

        fun refused(
            overwrite: Set<String>,
            confirm: ((LoadConfirmation) -> Boolean)? = null,
        ) = assertThatThrownBy { run(host, mapping = PEOPLE, overwrite = overwrite, deleteGone = true, confirm = confirm) }
            .isInstanceOf(LoadRefusedException::class.java)
        refused(setOf("Sales.Customer"))
        refused(setOf("Sales.Customer")) { false }
        refused(setOf("Sales.Nothing"))
        assertThat(host.state()).isEqualTo(before)
        val updates = audited(host, "update")
        val deletes = audited(host, "delete")

        var asked: LoadConfirmation? = null
        val forced =
            run(host, mapping = PEOPLE, batchSize = batchSize, overwrite = setOf("Sales.Customer"), deleteGone = true, confirm = {
                asked = it
                true
            })

        // P6 is deleted; P7 was changed here and the deal has no version, so both are kept.
        assertThat(asked).isEqualTo(LoadConfirmation(2, 1))
        assertThat(forced.deletedGone).isOne()
        assertThat(names(host)).containsExactly("P1 new-1", "P2 old-2", "P3 new-3", "P7 person-7", "P8 old-8")
        assertThat(
            listed(forced),
        ).containsExactly("clients:4 deleted", "clients:5 erased", "clients:7 gone", "deals:1 not-updatable", "deals:2 gone")
        assertThat(listOf(audited(host, "update"), audited(host, "delete"))).containsExactly(updates + 2, deletes + 1)
        assertThat(behind(host)).containsExactly("oldshop:clients:7")

        val last = run(host, mapping = PEOPLE)
        assertThat(counts(last.entries[0])).containsExactly(6, 0, 0, 4, 0, 1, 1)
    }

    @Test
    fun `a row that refers to an erased record says so`() {
        val host = host()
        write("clients", clients(3))
        write("bills", emptyList())
        run(host)
        change(host) {
            host.context
                .getBean(
                    LoadErasure::class.java,
                ).forget("Sales.Customer", KEY.idOf(TENANT_A, "Sales.Customer", "oldshop:clients:2"))
        }
        val bills = bills(3)
        bills[0]["client_id"] = 2
        bills[1]["client_id"] = 99
        bills[2]["client_id"] = 1
        write("bills", bills)

        val result = run(host)

        assertThat(result.rejected.map { "${it.legacyId} ${it.field} ${it.code}" })
            .containsExactlyInAnyOrder(
                "oldshop:bills:1 customerId Eolent.Load.ReferenceErased",
                "oldshop:bills:2 customerId Eolent.Validation.UnknownValue",
            )
    }

    @Test
    fun `an issued document of an erased record is loaded and names what is left`() {
        val host = host(properties = mapOf("sales.resolvesErased" to "true"))
        write("clients", clients(3))
        write("bills", emptyList())
        run(host)
        val left = KEY.idOf(TENANT_A, "Sales.Customer", "oldshop:clients:2")
        change(host) { host.context.getBean(LoadErasure::class.java).forget("Sales.Customer", left) }
        val bills = bills(2)
        bills[0]["client_id"] = 2
        bills[1]["client_id"] = 99
        write("bills", bills)

        val result = run(host)

        assertThat(result.rejected.map { "${it.legacyId} ${it.field} ${it.code}" })
            .containsExactly("oldshop:bills:2 customerId Eolent.Validation.UnknownValue")
        change(host) {
            assertThat(host.entities.createQuery("select i.customerId from Invoice i", UUID::class.java).resultList)
                .containsExactly(left)
        }
    }

    @Test
    fun `a change made while the run is at work is not overwritten`() {
        val host = host()
        write("clients", listOf(person(1), person(2)))
        write("deals", emptyList())
        run(host, mapping = PEOPLE)
        write("clients", listOf(person(1, "new-1"), person(2, "new-2")))
        val second = idOf("Sales.Customer", "oldshop:clients:2")
        host.switches.beforeUpdate = { id ->
            if (id == second) elsewhere(host, "update sales_customer set name = 'person', version = version + 100 where id = ?", id)
        }

        val result = run(host, mapping = PEOPLE)

        assertThat(names(host)).containsExactly("P1 new-1", "P2 person")
        assertThat(listed(result)).containsExactly("clients:2 kept conflict")
        assertThat(counts(result.entries[0])).containsExactly(2, 0, 1, 0, 1, 0, 0)
    }

    @Test
    fun `a record that a handler of the load changed still follows its old row`() {
        val host = host()
        writeSample()
        run(host)
        val clients = clients()
        clients[0]["last"] = "Changed"
        write("clients", clients)

        val result = run(host)

        assertThat(counts(result.entries[0])).containsExactly(CUSTOMERS, 0, 1, CUSTOMERS - 1, 0, 0, 0)
        assertThat(result.listed).isEmpty()
        assertThat(behind(host)).isEmpty()
    }

    @Test
    fun `a record that a later row of its batch changed follows its old row`() {
        val host = host()
        write("clients", listOf(person(1), person(2)))
        write("deals", emptyList())
        run(host, mapping = PEOPLE)
        write("clients", listOf(person(1, "new-1"), person(2, "new-2")))
        val (first, second) = listOf(1, 2).map { idOf("Sales.Customer", "oldshop:clients:$it") }
        host.switches.alsoChanges = { id -> first.takeIf { id == second } }

        val result = run(host, mapping = PEOPLE)

        assertThat(counts(result.entries[0])).containsExactly(2, 0, 2, 0, 0, 0, 0)
        assertThat(behind(host)).isEmpty()
    }

    @Test
    fun `a record that its create gives an owner afterwards has no mark of a missing one`() {
        val host = host()
        host.switches.adoptedBy = UUID.randomUUID()
        write("projects", listOf(old(1, "one")))

        val result = run(host, mapping = PROJECTS)

        assertThat(result.marked).isEmpty()
        assertThat(marks(host)).isEmpty()
    }

    @Test
    fun `fields of later are filled in a second pass also in a circle`() {
        val host = host()
        write("clients", listOf(person(1, referrer = 2), person(2, referrer = 1), person(3, referrer = 99)))
        write("deals", emptyList())

        val result = run(host, mapping = PEOPLE, batchSize = 1)

        assertThat(names(host)).containsExactly("P1 old-1 P2", "P2 old-2 P1", "P3 old-3")
        assertThat(
            result.marked.map { "${it.legacyId} ${it.field} ${it.code}" },
        ).containsExactly("oldshop:clients:3 referredById unresolved")
        assertThat(marks(host)).hasSize(1)
        assertThat(behind(host)).isEmpty()
        // The load entry of the entity, and no change entry or event of the second pass.
        assertThat(host.events()).hasSize(1)
        val again = run(host, mapping = PEOPLE)
        assertThat(counts(again.entries[0])).containsExactly(3, 0, 0, 3, 0, 0, 0)

        write("clients", listOf(person(1, referrer = 3), person(2, referrer = 1), person(3, referrer = 4), person(4)))
        run(host, mapping = PEOPLE, batchSize = 1)

        assertThat(names(host)).containsExactly("P1 old-1 P3", "P2 old-2 P1", "P3 old-3 P4", "P4 old-4")
        assertThat(marks(host)).isEmpty()
        assertThat(behind(host)).isEmpty()
    }

    @Test
    fun `a later reference is filled in by the run that brings its target`() {
        val host = host()
        write("clients", listOf(person(1), person(3, referrer = 99)))
        write("deals", emptyList())
        run(host, mapping = PEOPLE)

        fun versions() = host.customers().sortedBy { it.code }.map { it.version }
        val before = versions()

        run(host, mapping = PEOPLE)

        // Still without a target: nothing is written again, and the mark stays.
        assertThat(versions()).isEqualTo(before)
        assertThat(marks(host)).containsExactly("unresolved")

        write("clients", listOf(person(1), person(3, referrer = 99), person(99)))
        run(host, mapping = PEOPLE)

        assertThat(names(host)).containsExactly("P1 old-1", "P3 old-3 P99", "P99 old-99")
        assertThat(marks(host)).isEmpty()
        assertThat(behind(host)).isEmpty()
    }

    @Test
    fun `a record that a person changes during the second pass is kept and listed`() {
        val host = host()
        write("clients", listOf(person(1), person(2, referrer = 1)))
        write("deals", emptyList())
        var renamed = false
        host.switches.beforeUpdate = { id ->
            if (!renamed) {
                renamed = true
                elsewhere(host, "update sales_customer set name = 'typed', version = version + 1 where id = ?", id)
            }
        }

        val result = run(host, mapping = PEOPLE, batchSize = 1)

        assertThat(renamed).isTrue()
        assertThat(listed(result)).contains("clients:2 kept conflict")
        assertThat(names(host)).contains("P2 typed")
    }

    @ParameterizedTest
    // In the first pass, in the second pass, and in the updates of a second run.
    @ValueSource(strings = ["create", "later", "update"])
    fun `a run that stops and goes on ends like one that did not`(where: String) {
        val whole = host()
        val stopped = host()
        val first = (1..6).map { person(it, referrer = (it % 6) + 1) }
        val second = (1..6).map { person(it, "new-$it", ((it + 1) % 6) + 1) }
        write("deals", emptyList())
        write("clients", first)
        var updates = 0
        val stop: (UUID) -> Unit = { if (++updates >= 4) error("the process stops") }
        if (where == "create") {
            stopped.switches.before = { if (it == "P5") error("the process stops") }
        } else if (where == "later") {
            stopped.switches.beforeUpdate = stop
        }

        run(whole, mapping = PEOPLE, batchSize = 2)
        if (where != "update") {
            assertThatThrownBy { run(stopped, mapping = PEOPLE, batchSize = 2) }.isInstanceOf(LoadFailedException::class.java)
            stopped.switches.before = null
            stopped.switches.beforeUpdate = null
        }

        run(stopped, mapping = PEOPLE, batchSize = 2)
        write("clients", second)
        run(whole, mapping = PEOPLE, batchSize = 2)
        if (where == "update") {
            stopped.switches.beforeUpdate = stop
            assertThatThrownBy { run(stopped, mapping = PEOPLE, batchSize = 2) }.isInstanceOf(LoadFailedException::class.java)
            stopped.switches.beforeUpdate = null
        }

        val resumed = run(stopped, mapping = PEOPLE, batchSize = 2)

        assertThat(resumed.listed).isEmpty()
        assertThat(names(stopped)).isEqualTo(names(whole))
        assertThat(stopped.state()).isEqualTo(whole.state())
        assertThat(behind(stopped)).isEmpty()
        assertThat(names(stopped)[0]).isEqualTo("P1 new-1 P3")
    }

    @Test
    fun `marks are written anew by an update and go with a purge`() {
        val host = host()
        write("clients", listOf(person(1)))
        write("deals", listOf(old(1, "one")))
        run(host, mapping = PEOPLE)
        assertThat(marks(host)).containsExactly("no-owner")

        val id = idOf("Sales.Deal", "oldshop:deals:1")
        change(host) { host.entities.remove(host.entities.find(Deal::class.java, id)) }

        assertThat(marks(host)).isEmpty()
        val result = run(host, mapping = PEOPLE)
        assertThat(result.listed.map { "${it.legacyId} ${it.code}" }).containsExactly("oldshop:deals:1 deleted")
    }

    private fun projects(host: Host): List<String> =
        TenantContext.inTenant(TENANT_A) {
            RecordScopes.runAsSystem {
                host.context.getBean(UnitOfWork::class.java).run {
                    host.entities
                        .createQuery("select p.title from Project p", String::class.java)
                        .resultList
                        .sorted()
                }
            }
        }

    private fun deleteGone(host: Host): LoadResult = run(host, mapping = PROJECTS, deleteGone = true, confirm = { true })

    @Test
    fun `a delete that the module or a foreign key refuses keeps the record and lists it`() {
        val host = host()
        write("projects", listOf(old(1, "locked"), old(2, "noted"), old(3, "free")))
        run(host, mapping = PROJECTS)
        val noted = idOf("Sales.Project", "oldshop:projects:2")
        change(host) { host.entities.persist(ProjectNote(UUID.randomUUID(), noted)) }

        write("projects", emptyList())
        val result = deleteGone(host)

        assertThat(result.deletedGone).isOne()
        assertThat(listed(result)).containsExactly("projects:1 gone", "projects:2 gone")
        assertThat(projects(host)).containsExactly("locked", "noted")
    }

    @Test
    fun `a record deleted as gone is listed as deleted by later runs and never loaded again`() {
        val host = host()
        write("projects", listOf(old(1, "one")))
        run(host, mapping = PROJECTS)
        write("projects", emptyList())
        assertThat(deleteGone(host).deletedGone).isOne()

        val still = deleteGone(host)
        assertThat(still.deletedGone).isZero()
        assertThat(listed(still)).containsExactly("projects:1 deleted")

        write("projects", listOf(old(1, "one again")))
        val back = deleteGone(host)
        assertThat(back.deletedGone).isZero()
        assertThat(listed(back)).containsExactly("projects:1 deleted")
        assertThat(projects(host)).isEmpty()
    }

    @Test
    fun `a row that where leaves out now is gone and delete-gone deletes its record`() {
        val host = host()
        val open = old(1, "one") + ("state" to "open")
        val other = old(2, "two") + ("state" to "open")
        write("projects", listOf(open, other))
        run(host, mapping = OPEN_PROJECTS)

        write("projects", listOf(open, other + ("state" to "closed")))
        val listedOnly = run(host, mapping = OPEN_PROJECTS)
        assertThat(listed(listedOnly)).containsExactly("projects:2 gone")
        assertThat(projects(host)).containsExactly("one", "two")

        val result = run(host, mapping = OPEN_PROJECTS, deleteGone = true, confirm = { true })

        assertThat(result.deletedGone).isOne()
        assertThat(projects(host)).containsExactly("one")
    }

    @Test
    fun `an absent old row and a left out one are counted apart`() {
        val host = host()
        val rows = listOf(1 to "one", 2 to "two", 3 to "three").map { (id, title) -> old(id, title) + ("state" to "open") }
        write("projects", rows)
        run(host, mapping = OPEN_PROJECTS)
        write("projects", listOf(rows[0], rows[1] + ("state" to "closed")))

        val listedOnly = run(host, mapping = OPEN_PROJECTS)
        assertThat(listedOnly.entries.single().let { it.goneAbsent to it.goneLeftOut }).isEqualTo(1 to 1)

        var asked: LoadConfirmation? = null
        val result =
            run(host, mapping = OPEN_PROJECTS, deleteGone = true, confirm = {
                asked = it
                true
            })

        assertThat(asked).isEqualTo(LoadConfirmation(0, 2, 1))
        assertThat(result.deletedGone).isEqualTo(2)
        assertThat(result.entries.single().let { it.goneAbsent to it.goneLeftOut }).isEqualTo(1 to 1)
        assertThat(projects(host)).containsExactly("one")

        // The check, a command of its own, reads the counts of the run again.
        val folder = Files.createTempDirectory("report")
        val report =
            host.context.getBean(LoadRunnerFactory::class.java).runner().check(
                LoadCheckRequest(LoadMapping.parse(OPEN_PROJECTS), FolderLoadSource(this.folder), TENANT_A, null, folder, "1.2.3"),
            )
        assertThat(report.counts.single().let { it.goneAbsent to it.goneLeftOut }).isEqualTo(1 to 1)
        assertThat(folder.resolve("report.json").toFile().readText()).contains("\"goneAbsent\" : 1", "\"goneLeftOut\" : 1")
        assertThat(folder.resolve("report.html").toFile().readText()).contains("Old row not there", "Old row left out")
    }

    @Test
    fun `a left out row with a key of an unsupported type stops nothing`() {
        val host = host()
        write("projects", listOf(old(1, "one") + ("state" to "open"), old(2, "two") + ("state" to "closed")))
        val source = oddKeys(FolderLoadSource(folder))

        val first = run(host, mapping = OPEN_PROJECTS, source = source).entries.single()
        val again = run(host, mapping = OPEN_PROJECTS, source = source, deleteGone = true, confirm = { true }).entries.single()

        assertThat(listOf(first.read, first.created, first.leftOut)).containsExactly(2, 1, 1)
        assertThat(listOf(again.read, again.unchanged, again.leftOut)).containsExactly(2, 1, 1)
        assertThat(projects(host)).containsExactly("one")
    }

    // Gives the rows whose state is "closed" a key of a type that cannot be one.
    private fun oddKeys(inner: LoadSource) =
        LoadSource {
            val snapshot = inner.open()
            object : LoadSnapshot by snapshot {
                override fun read(
                    read: LoadRead,
                    row: (List<Any?>) -> Unit,
                ) = snapshot.read(read) { values ->
                    row(if ("closed" in values) listOf<Any?>(Duration.ofDays(1)) + values.drop(1) else values)
                }
            }
        }

    @Test
    fun `a change made while a record is being deleted keeps the record`() {
        val host = host()
        write("projects", listOf(old(1, "one"), old(2, "two")))
        run(host, mapping = PROJECTS)
        write("projects", emptyList())
        val second = idOf("Sales.Project", "oldshop:projects:2")
        // A person's save that lands between the look of the run and the delete of the module.
        host.switches.beforeDelete = { id ->
            if (id == second) elsewhere(host, "update sales_project set title = 'person', version = version + 100 where id = ?", id)
        }

        // What keeps the record differs. PostgreSQL shows the module the person's version, so its delete succeeds: inside
        // its transaction the row is gone, the versions are compared after it and the row is taken back. MySQL's
        // transaction still reads the version of before, so the delete itself finds no row with it.
        val gone = mutableListOf<Boolean>()
        host.switches.afterDelete = { id ->
            gone +=
                host.entities
                    .createQuery("select count(p) from Project p where p.id = :id", Long::class.javaObjectType)
                    .setParameter("id", id)
                    .singleResult == 0L
        }

        val result = deleteGone(host)

        assertThat(gone).isEqualTo(if (LoadDatabase.isMySql) listOf(true) else listOf(true, true))
        assertThat(result.deletedGone).isOne()
        assertThat(listed(result)).containsExactly("projects:2 gone")
        assertThat(projects(host)).containsExactly("person")
    }

    @Test
    fun `a change made while the second pass is at work is not overwritten`() {
        val host = host()
        write("clients", listOf(person(1, referrer = 2), person(2, referrer = 1)))
        write("deals", emptyList())
        val second = idOf("Sales.Customer", "oldshop:clients:2")
        host.switches.beforeUpdate = { id ->
            if (id == second) elsewhere(host, "update sales_customer set name = 'person', version = version + 100 where id = ?", id)
        }

        run(host, mapping = PEOPLE)

        assertThat(names(host)).containsExactly("P1 old-1 P2", "P2 person")
        host.switches.beforeUpdate = null
        val again = run(host, mapping = PEOPLE)
        assertThat(listed(again)).containsExactly("clients:2 kept")
        assertThat(names(host)).containsExactly("P1 old-1 P2", "P2 person")
    }

    @Test
    fun `a loaded record without an owner keeps that mark after an update`() {
        val host = host()
        write("projects", listOf(old(1, "one")))
        run(host, mapping = PROJECTS)
        write("projects", listOf(old(1, "renamed")))

        val result = run(host, mapping = PROJECTS)

        assertThat(result.entries[0].updated).isOne()
        assertThat(result.marked.map { it.code }).containsExactly("no-owner")
        assertThat(marks(host)).containsExactly("no-owner")
    }

    @Test
    fun `a user who was missing and is now in the users file is filled in by the next run`() {
        val host = host()
        val file = folder.resolve("users.csv")
        val ann = UUID.randomUUID()
        host.context.getBean(Users::class.java).all += Triple(TENANT_A, ann, "ann@example.com")
        val mapping =
            """
            { "mappingVersion": "1", "source": "oldshop", "timeZone": "UTC",
              "users": { "from": "people", "key": "id", "email": "email" },
              "entities": [{ "target": "Sales.Customer", "from": "clients", "key": ["id"], "fields": { "code": { "column": "code" }, "name": { "column": "first" }, "sellerId": { "user": "seller" } } }] }
            """.trimIndent()
        write("people", listOf(mapOf("id" to 1, "email" to "old@example.com")))
        val clients = clients(1)
        clients[0]["seller"] = 1
        write("clients", clients)
        val first = run(host, mapping = mapping, usersFile = file)
        assertThat(first.listed.filter { it.code == "unmatched-user" }).hasSize(1)

        val lines = Files.readAllLines(file).toMutableList()
        lines[1] += ann.toString()
        Files.write(file, lines)
        val second = run(host, mapping = mapping, usersFile = file)

        assertThat(second.entries[0].updated).isOne()
        assertThat(second.listed).isEmpty()
        assertThat(host.customers().single().sellerId).isEqualTo(ann)
    }
}
