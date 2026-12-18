package com.eolentislabs.eolent.audit.api

import com.eolentislabs.eolent.audit.application.AuditConsumer
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.audit.AuditChange
import com.eolentislabs.eolent.kernel.audit.AuditEntryFactory
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private val TENANT_A = TenantInfo(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), "alpha", TenantStatus.ACTIVE, "Alpha")
private val TENANT_B = TenantInfo(UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f"), "beta", TenantStatus.ACTIVE, "Beta")
private val USER_A = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000a"), TENANT_A.id)
private val USER_B = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000b"), TENANT_B.id)
private val OPERATOR = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-00000000000c"), null)
private val USER_C = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000d"), TENANT_A.id)
private val READ = setOf(PermissionName("Audit.AuditLogs.Read"))
private val READ_NOTES = READ + PermissionName("Notes.Notes.ReadAll")

private fun JsonNode.elements(): List<JsonNode> = (0 until size()).map { get(it) }

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class AuditTestApplication {
    @Bean
    open fun tenants(): TenantDirectory =
        object : TenantDirectory {
            override fun findById(id: UUID) = listOf(TENANT_A, TENANT_B).firstOrNull { it.id == id }

            override fun findBySlug(slug: String) = listOf(TENANT_A, TENANT_B).firstOrNull { it.slug == slug }
        }

    @Bean
    open fun grants(): RoleGrants =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ): Set<PermissionName> =
                when (principalId) {
                    USER_A.id, USER_B.id -> READ
                    USER_C.id -> READ_NOTES
                    else -> emptySet()
                }

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun hostGrants(principalId: UUID): Set<PermissionName> = emptySet()

            override fun isHostAdministrator(principalId: UUID) = false
        }
}

/** The database of this run: -Peolent.db=postgres:18 (or mysql:9.7, ...); one container for the whole run. */
object TestDatabase {
    private val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"

    private val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> = if (image.startsWith("mysql:")) MySQLContainer(image) else PostgreSQLContainer(image)
        db.also { it.start() }
    }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { container.jdbcUrl }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
        registry.add("spring.jpa.open-in-view") { "false" }
        registry.add("eolent.data.outbox.dispatch") { "false" }
    }
}

/** The audit log (hub spec/audit.md): the consumer's write, and the read-only API, on a real database. */
@SpringBootTest(
    classes = [AuditTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.list.cursor-key=YXVkaXQgdGVzdCBjdXJzb3Iga2V5IDAxMjM0NTY3ODk=",
    ],
)
@AutoConfigureRestTestClient
class AuditLogTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val consumer: AuditConsumer,
        private val dataSource: javax.sql.DataSource,
        events: EventEnvelopeFactory,
        ids: IdGenerator,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val entries = AuditEntryFactory(events, ids, Clock.systemUTC())

        @BeforeEach
        fun clear() {
            jdbc.update("delete from eolent_audit_entry")
            jdbc.update("delete from eolent_audit_host_entry")
            jdbc.update("delete from eolent_audit_entry_id")
        }

        private fun change(
            caller: Caller = USER_A,
            kind: AuditKind = AuditKind.CREATE,
            resourceId: String = UUID.randomUUID().toString(),
            resourceType: String = "Widgets.Widget",
        ): EventEnvelope =
            TenantContext.run(caller.tenantId, caller) {
                entries.createChange(
                    kind,
                    resourceType,
                    resourceId,
                    caller.tenantId,
                    listOf(AuditChange.created("/name", JsonNodeFactory.instance.stringNode("w"))),
                )
            }

        private fun deliver(envelope: EventEnvelope): EventEnvelope =
            envelope.also { e -> TenantContext.run(e.context.tenantId, null) { consumer.handle(e) } }

        private fun get(
            path: String,
            caller: Caller = USER_A,
        ): Pair<Int, JsonNode?> {
            val result =
                client
                    .get()
                    .uri(path)
                    .headers { it.setBearerAuth(tokens.issue(caller)) }
                    .exchange()
                    .returnResult(String::class.java)
            if (result.status.value() == 200) assertEquals("private, no-store", result.responseHeaders.cacheControl)
            return result.status.value() to result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree)
        }

        private fun ids(
            path: String,
            caller: Caller = USER_A,
        ): List<String> =
            get(path, caller)
                .second!!
                .get("items")
                .elements()
                .map { it.get("id").stringValue() }

        @Test
        fun `an entry is written once, as its event carried it, and read back`() {
            val event = deliver(change())
            deliver(event)
            assertEquals(1, jdbc.queryForObject("select count(*) from eolent_audit_entry", Int::class.java))
            val (status, entry) = get("/api/v1/audit-logs/${event.id}")
            assertEquals(200, status)
            assertEquals(event.data, entry)
        }

        @Test
        fun `an entry that is not valid, or not its event's, is refused and never written`() {
            val event = change()
            val broken = event.copy(data = event.data.deepCopy().put("kind", "nonsense"))
            val invalid = assertFailsWith<IllegalArgumentException> { deliver(broken) }
            assertTrue(invalid.message.orEmpty().contains("/kind"), "not the schema's refusal of the kind: ${invalid.message}")
            val otherId = event.copy(id = UUID.randomUUID())
            val mismatch = assertFailsWith<IllegalArgumentException> { deliver(otherId) }
            assertTrue(mismatch.message.orEmpty().contains("the entry id is not the event id"), mismatch.message)
            assertEquals(0, jdbc.queryForObject("select count(*) from eolent_audit_entry", Int::class.java))
        }

        @Test
        fun `an id in another tenant's log is refused`() {
            val event = deliver(change())
            val stolen = change(USER_B).let { b -> b.copy(id = event.id, data = b.data.deepCopy().put("id", event.id.toString())) }
            val clash = assertFailsWith<IllegalArgumentException> { deliver(stolen) }
            assertTrue(clash.message.orEmpty().contains("another tenant's log"), clash.message)
        }

        @Test
        fun `a host entry and a tenant's entry never share an id, whichever came first`() {
            val tenantEntry = deliver(change())
            val hostClash =
                change(OPERATOR).let { h ->
                    h.copy(id = tenantEntry.id, data = h.data.deepCopy().put("id", tenantEntry.id.toString()))
                }
            val first = assertFailsWith<IllegalArgumentException> { deliver(hostClash) }
            assertTrue(first.message.orEmpty().contains("another tenant's log"), first.message)
            val hostEntry = deliver(change(OPERATOR))
            deliver(hostEntry)
            assertEquals(1, jdbc.queryForObject("select count(*) from eolent_audit_host_entry", Int::class.java))
            val tenantClash = change().let { t -> t.copy(id = hostEntry.id, data = t.data.deepCopy().put("id", hostEntry.id.toString())) }
            assertFailsWith<IllegalArgumentException> { deliver(tenantClash) }
            assertEquals(1, jdbc.queryForObject("select count(*) from eolent_audit_entry", Int::class.java))
        }

        @Test
        fun `a host entry and a tenant's entry racing with one id land in one log only`() {
            repeat(10) {
                val tenantEntry = change()
                val hostEntry =
                    change(OPERATOR).let { h -> h.copy(id = tenantEntry.id, data = h.data.deepCopy().put("id", tenantEntry.id.toString())) }
                val start = java.util.concurrent.CountDownLatch(1)
                val threads =
                    listOf(tenantEntry, hostEntry).map { envelope ->
                        Thread.ofVirtual().start {
                            start.await()
                            val _ = runCatching { deliver(envelope) }
                        }
                    }
                start.countDown()
                threads.forEach { it.join() }
                val logs =
                    listOf("eolent_audit_entry", "eolent_audit_host_entry").sumOf { table ->
                        jdbc
                            .queryForObject(
                                "select count(*) from $table where id = ?",
                                Int::class.java,
                                idParameter(tenantEntry.id),
                            )!!
                    }
                assertEquals(1, logs, "the id is in both logs")
            }
        }

        @Test
        fun `entries about records of an entity with record access are shown only to a reader who holds its readAll`() {
            val widget = deliver(change())
            val note = deliver(change(resourceType = "Notes.Note"))
            val other = deliver(change(resourceType = "Notes.Note", resourceId = "second"))
            // The reader without Notes.Notes.ReadAll sees the rest of the log, and the hidden entry is a 404, as an absent one.
            assertEquals(listOf(widget.id.toString()), ids("/api/v1/audit-logs"))
            assertEquals(404, get("/api/v1/audit-logs/${note.id}").first)
            assertEquals(200, get("/api/v1/audit-logs/${widget.id}").first)
            // The filters cannot bring it back, and the total does not count it.
            assertEquals(emptyList(), ids("/api/v1/audit-logs?filter[resource.type]=Notes.Note"))
            assertEquals(emptyList(), ids("/api/v1/audit-logs?filter[resource.id]=second"))
            assertEquals(1, get("/api/v1/audit-logs?includeTotal=true").second!!.get("totalCount").intValue())
            // The reader who holds it sees every entry, and the other entity's too.
            assertEquals(setOf(widget.id, note.id, other.id).map { it.toString() }.toSet(), ids("/api/v1/audit-logs", USER_C).toSet())
            assertEquals(200, get("/api/v1/audit-logs/${note.id}", USER_C).first)
            assertEquals(3, get("/api/v1/audit-logs?includeTotal=true", USER_C).second!!.get("totalCount").intValue())
            assertEquals(2, ids("/api/v1/audit-logs?filter[resource.type]=Notes.Note", USER_C).size)
        }

        @Test
        fun `another tenant cannot see an entry, and a foreign, missing or malformed id is the same 404`() {
            val event = deliver(change())
            assertEquals(404, get("/api/v1/audit-logs/${event.id}", USER_B).first)
            assertEquals(404, get("/api/v1/audit-logs/${UUID.randomUUID()}").first)
            assertEquals(404, get("/api/v1/audit-logs/not-a-uuid").first)
            assertTrue(event.id.toString() !in ids("/api/v1/audit-logs", USER_B), "tenant B's log shows tenant A's entry")
        }

        @Test
        fun `the list is newest first, filters, ranges, sorts and pages`() {
            val events = (1..5).map { deliver(change(kind = if (it == 3) AuditKind.UPDATE else AuditKind.CREATE)) }
            val newestFirst =
                events
                    .sortedWith(
                        compareByDescending<EventEnvelope> { it.time }.thenByDescending { it.id },
                    ).map { it.id.toString() }
            assertEquals(newestFirst, ids("/api/v1/audit-logs"))
            assertEquals(newestFirst.reversed(), ids("/api/v1/audit-logs?sort=occurredAt"))
            assertEquals(listOf(events[2].id.toString()), ids("/api/v1/audit-logs?filter[kind]=update"))
            val trace = events[1].data.get("traceId").stringValue()
            assertEquals(listOf(events[1].id.toString()), ids("/api/v1/audit-logs?filter[traceId]=$trace"))
            val after = Instant.parse(events[3].data.get("occurredAt").stringValue())
            assertTrue(
                ids("/api/v1/audit-logs?filter[occurredAt][gte]=$after").all { id ->
                    events.first { it.id.toString() == id }.time >=
                        after
                },
            )
            val first = get("/api/v1/audit-logs?limit=2&includeTotal=true").second!!
            assertEquals(5, first.get("totalCount").intValue())
            val second = ids("/api/v1/audit-logs?limit=2&cursor=${first.get("nextCursor").stringValue()}")
            assertEquals(newestFirst.subList(2, 4), second)
            assertEquals(400, get("/api/v1/audit-logs?filter[occurredAt]=$after").first, "a time is filtered by a range only")
            assertEquals(400, get("/api/v1/audit-logs?q=anything").first, "the log is not searchable")
        }

        @Test
        fun `the log has no operation that writes`() {
            for (method in listOf("POST", "PUT", "PATCH", "DELETE")) {
                val status =
                    client
                        .method(
                            org.springframework.http.HttpMethod
                                .valueOf(method),
                        ).uri("/api/v1/audit-logs")
                        .headers { it.setBearerAuth(tokens.issue(USER_A)) }
                        .exchange()
                        .returnResult(String::class.java)
                        .status
                        .value()
                // The path has no handler for the method: Spring answers 405 Method Not Allowed (the hub accepts 404 too).
                assertEquals(405, status, "$method answered $status")
            }
        }

        // The id as the database binds it: a UUID on PostgreSQL, its 16 bytes on MySQL.
        private fun idParameter(id: UUID): Any =
            com.eolentislabs.eolent.data.SqlVendor
                .of(dataSource)
                .uuid(id)!!

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
