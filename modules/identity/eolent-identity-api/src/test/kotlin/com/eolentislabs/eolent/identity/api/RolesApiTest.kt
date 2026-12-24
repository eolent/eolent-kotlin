package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.application.HostStores
import com.eolentislabs.eolent.identity.application.IdentityRoleGrants
import com.eolentislabs.eolent.identity.application.IdentityStores
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

internal val TENANT = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")
internal val ROLE_MANAGER = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000a"), TENANT)
internal val ADMIN = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000ad"), TENANT)

/** Agents of the administrator (reset tests): one granted the reset only, one the reset and the new address, one nothing. */
internal val AGENT_RESET = Caller(PrincipalKind.AGENT, UUID.fromString("0192f000-0000-7000-8000-0000000000b1"), TENANT, ADMIN.id)
internal val AGENT_RESET_AND_ADDRESS =
    Caller(PrincipalKind.AGENT, UUID.fromString("0192f000-0000-7000-8000-0000000000b2"), TENANT, ADMIN.id)
internal val AGENT_NOTHING = Caller(PrincipalKind.AGENT, UUID.fromString("0192f000-0000-7000-8000-0000000000b3"), TENANT, ADMIN.id)
internal val OPERATOR = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-0000000000f2"))
internal val HOST_ADMIN = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-0000000000f3"))
private val HELD =
    setOf(
        "Identity.Roles.Read",
        "Identity.Roles.Create",
        "Identity.Roles.Update",
        "Identity.Roles.Delete",
        "Identity.Roles.Grant",
        "Identity.Departments.Read",
        "Identity.Departments.Create",
        "Identity.Departments.Update",
        "Identity.Users.Read",
        "Identity.Users.Invite",
        "Identity.Users.Disable",
        "Identity.Users.AssignRoles",
        "Identity.Users.ResetSignIn",
        "Audit.AuditLogs.Read",
    ).map(::PermissionName)
        .toSet()

private fun JsonNode.elements(): List<JsonNode> = (0 until size()).map { get(it) }

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class IdentityTestApplication {
    /**
     * The role manager of the tests holds fixed permissions; everybody else holds what the identity module's own grants
     * give (the seeded administrator, the invited users, the seeded host operators).
     */
    @Bean
    open fun grants(
        stores: IdentityStores,
        host: HostStores,
    ): RoleGrants {
        val identity = IdentityRoleGrants(stores.assignments, host.assignments)
        return object : RoleGrants by identity {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ): Set<PermissionName> =
                when (principalId) {
                    ROLE_MANAGER.id -> {
                        HELD
                    }

                    AGENT_RESET.id -> {
                        setOf(PermissionName("Identity.Users.ResetSignIn"))
                    }

                    AGENT_RESET_AND_ADDRESS.id -> {
                        setOf(PermissionName("Identity.Users.ResetSignIn"), PermissionName("Identity.Users.ResetSignIn.NewAddress"))
                    }

                    AGENT_NOTHING.id -> {
                        emptySet()
                    }

                    else -> {
                        identity.tenantGrants(tenantId, principalId)
                    }
                }
        }
    }
}

/** The database of this run: -Peolent.db=postgres:18 (or mysql:9.7, ...); one container for the whole run. */
object TestDatabase : DatabaseOfItsOwn()

/** The database of the deployments without the tenants module: nothing the other tests seed is in it. */
object SingleDatabase : DatabaseOfItsOwn()

open class DatabaseOfItsOwn {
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
        // Every test class has a context of its own (and its pool), kept for the whole run: small pools keep the one database
        // under its connection limit.
        registry.add("spring.datasource.hikari.maximum-pool-size") { "4" }
        registry.add("eolent.data.outbox.dispatch") { "false" }
    }
}

/** The roles of a tenant and their grants (hub spec/permissions.md section 2, ADR 0011), on a real database. */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@AutoConfigureRestTestClient
class RolesApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val stores: IdentityStores,
        private val dataSource: DataSource,
    ) {
        private val mapper = JsonMapper.builder().build()

        @BeforeEach
        fun clear() {
            // The seeded tenant's creation event gives it its administrator role, once.
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, SqlVendor.of(dataSource))
        }

        private class Answer(
            val status: Int,
            val body: JsonNode?,
            val etag: String?,
        )

        private fun call(
            method: String,
            path: String,
            body: Any? = null,
            ifMatch: String? = null,
            contentType: MediaType = MediaType.APPLICATION_JSON,
            headers: Map<String, String> = emptyMap(),
        ): Answer {
            val spec =
                client
                    .method(HttpMethod.valueOf(method))
                    .uri(path)
                    .headers {
                        it.setBearerAuth(tokens.issue(ROLE_MANAGER))
                        ifMatch?.let { tag -> it.set("If-Match", tag) }
                        headers.forEach { (n, v) -> it.set(n, v) }
                    }
            val result =
                (if (body != null) spec.contentType(contentType).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return Answer(
                result.status.value(),
                result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree),
                result.responseHeaders.eTag,
            )
        }

        private fun create(name: String): Answer = call("POST", "/api/v1/roles", mapOf("name" to name))

        private fun code(answer: Answer): String? = answer.body?.get("code")?.stringValue()

        private fun items(answer: Answer): List<Pair<String, String>> =
            answer.body!!.get("errors").elements().map {
                it.get("code").stringValue() to
                    (it.get("pointer") ?: it.get("parameter")).stringValue()
            }

        private fun administrator(): JsonNode =
            call("GET", "/api/v1/roles")
                .body!!
                .get("items")
                .elements()
                .single { it.get("isAdministrator").booleanValue() }

        @Test
        fun `a new tenant has its administrator role, with every tenant permission, which cannot be changed or deleted`() {
            val admin = administrator()
            assertEquals("Tenant administrator", admin.get("name").stringValue())
            assertFalse(admin.get("isEveryone").booleanValue())
            val permissions = admin.get("permissions").elements().map { it.stringValue() }
            assertTrue("Identity.Roles.Grant" in permissions && "Audit.AuditLogs.Read" in permissions, permissions.toString())
            assertFalse("Tenants.Tenants.Switch" in permissions, "a host permission is never a tenant role's")
            val path = "/api/v1/roles/${admin.get("id").stringValue()}"
            val etag = call("GET", path).etag
            val patch = MediaType.parseMediaType("application/merge-patch+json")
            assertEquals("Identity.Roles.SystemRole", code(call("PATCH", path, mapOf("name" to "x"), etag, patch)))
            assertEquals("Identity.Roles.SystemRole", code(call("DELETE", path)))
            assertEquals(
                "Identity.Roles.SystemRole",
                code(
                    call(
                        "POST",
                        "$path/grants",
                        mapOf("permissions" to listOf("Audit.AuditLogs.Read")),
                    ),
                ),
            )
        }

        @Test
        fun `a role is created once by name, whatever its case, and the administrator's name is reserved`() {
            val created = create("Accountants")
            assertEquals(201, created.status)
            assertEquals("\"${created.body!!.get("version").stringValue()}\"", created.etag)
            assertEquals(emptyList(), created.body.get("permissions").elements())
            val taken = create("ACCOUNTANTS")
            assertEquals(409, taken.status)
            assertEquals("Identity.Roles.NameTaken", code(taken))
            assertEquals("ACCOUNTANTS", taken.body!!.get("name").stringValue())
            assertEquals("Identity.Roles.NameTaken", code(create("tenant ADMINISTRATOR")))
            assertEquals("Identity.Roles.NameTaken", code(create("seed:${UUID.randomUUID()}")), "the seed's names are reserved")
            assertEquals(listOf("Eolent.Validation.Required" to "/name"), items(call("POST", "/api/v1/roles", mapOf("name" to " "))))
            assertEquals(
                listOf("Eolent.Validation.TooLong" to "/description"),
                items(call("POST", "/api/v1/roles", mapOf("name" to "Long", "description" to "x".repeat(501)))),
            )
        }

        @Test
        fun `a role's changes are in the audit log`() {
            val id = create("Audited").body!!.get("id").stringValue()
            call("POST", "/api/v1/roles/$id/grants", mapOf("permissions" to listOf("Identity.Roles.Read")))
            dispatcher.dispatchDue()
            val kinds =
                call("GET", "/api/v1/audit-logs?filter[resource.id]=$id&sort=occurredAt").body!!.get("items").elements().map {
                    it.get("resource").get("type").stringValue() to it.get("kind").stringValue()
                }
            assertEquals(listOf("Identity.Role" to "create", "Identity.Role" to "update"), kinds)
        }

        @Test
        fun `a create with an Idempotency-Key is made once`() {
            val key = mapOf("Idempotency-Key" to "role-" + UUID.randomUUID())
            val first = call("POST", "/api/v1/roles", mapOf("name" to "Auditors"), headers = key)
            val again = call("POST", "/api/v1/roles", mapOf("name" to "Auditors"), headers = key)
            assertEquals(201, first.status)
            assertEquals(first.body, again.body)
            assertEquals(
                1,
                jdbc.queryForObject("select count(*) from eolent_identity_role where normalized_name = 'auditors'", Int::class.java),
            )
        }

        @Test
        fun `a change needs a current If-Match, and changes the version`() {
            val role = create("Sales")
            val path = "/api/v1/roles/${role.body!!.get("id").stringValue()}"
            val patch = MediaType.parseMediaType("application/merge-patch+json")
            assertEquals(428, call("PATCH", path, mapOf("description" to "x"), contentType = patch).status)
            assertEquals(412, call("PATCH", path, mapOf("description" to "x"), "\"stale\"", patch).status)
            val changed = call("PATCH", path, mapOf("name" to "Sales team", "description" to "They sell"), role.etag, patch)
            assertEquals(200, changed.status)
            assertEquals("Sales team", changed.body!!.get("name").stringValue())
            assertEquals("They sell", changed.body.get("description").stringValue())
            assertNotEquals(role.etag, changed.etag)
            assertEquals(
                listOf("Eolent.Validation.Invalid" to "/name", "Eolent.Validation.Invalid" to "/description"),
                items(call("PATCH", path, mapOf("name" to 7, "description" to listOf("x")), changed.etag, patch)),
            )
            assertEquals(412, call("PATCH", path, mapOf("description" to 42), role.etag, patch).status, "a stale If-Match comes first")
            val cleared = call("PATCH", path, mapOf("description" to null), changed.etag, patch)
            assertTrue(cleared.body!!.get("description") == null || cleared.body.get("description").isNull, "null clears the description")
            assertEquals(
                listOf("Eolent.Validation.Required" to "/name"),
                items(call("PATCH", path, mapOf("name" to null), cleared.etag, patch)),
            )
        }

        @Test
        fun `a grant gives only permissions the caller holds, all or nothing, and only tenant ones`() {
            val role = create("Readers")
            val path = "/api/v1/roles/${role.body!!.get("id").stringValue()}/grants"
            val granted = call("POST", path, mapOf("permissions" to listOf("Audit.AuditLogs.Read", "Identity.Roles.Read")))
            assertEquals(200, granted.status)
            assertEquals(
                listOf("Audit.AuditLogs.Read", "Identity.Roles.Read"),
                granted.body!!
                    .get("permissions")
                    .elements()
                    .map { it.stringValue() },
            )
            val notHeld = call("POST", path, mapOf("permissions" to listOf("Identity.Roles.Read", "Identity.Users.Update")))
            assertEquals(403, notHeld.status)
            assertEquals("Eolent.PermissionNotHeld", code(notHeld))
            val unknown = call("POST", path, mapOf("permissions" to listOf("Tenants.Tenants.Switch", "Nope.Never.Here")))
            assertEquals(
                listOf("Eolent.Validation.UnknownValue" to "/permissions/0", "Eolent.Validation.UnknownValue" to "/permissions/1"),
                items(unknown),
            )
            assertEquals(204, call("DELETE", "$path/Identity.Roles.Read").status)
            assertEquals(204, call("DELETE", "$path/Identity.Roles.Read").status, "taking what the role does not have changes nothing")
            assertEquals(
                listOf("Audit.AuditLogs.Read"),
                call(
                    "GET",
                    "/api/v1/roles/${role.body.get("id").stringValue()}",
                ).body!!.get("permissions").elements().map { it.stringValue() },
            )
        }

        @Test
        fun `concurrent grants of one permission both succeed and grant it once`() {
            repeat(5) { round ->
                val id = create("Racers $round").body!!.get("id").stringValue()
                val start = java.util.concurrent.CountDownLatch(1)
                val statuses = java.util.concurrent.ConcurrentLinkedQueue<Int>()
                val threads =
                    (1..2).map {
                        Thread.ofVirtual().start {
                            start.await()
                            statuses +=
                                call("POST", "/api/v1/roles/$id/grants", mapOf("permissions" to listOf("Identity.Roles.Read"))).status
                        }
                    }
                start.countDown()
                threads.forEach { it.join() }
                assertEquals(listOf(200, 200), statuses.toList(), "round $round")
                val permissions =
                    call("GET", "/api/v1/roles/$id")
                        .body!!
                        .get("permissions")
                        .elements()
                        .map { it.stringValue() }
                assertEquals(listOf("Identity.Roles.Read"), permissions)
            }
        }

        @Test
        fun `a role somebody holds is not deleted, one nobody holds is`() {
            val id = create("Temporary").body!!.get("id").stringValue()
            val vendor = SqlVendor.of(dataSource)
            jdbc.update(
                "insert into eolent_identity_role_assignment (principal_id, role_id, tenant_id, created_at) values (?, ?, ?, ?)",
                vendor.uuid(UUID.randomUUID()),
                vendor.uuid(UUID.fromString(id)),
                vendor.uuid(TENANT),
                vendor.instant(Instant.now()),
            )
            assertEquals("Identity.Roles.InUse", code(call("DELETE", "/api/v1/roles/$id")))
            jdbc.update("delete from eolent_identity_role_assignment where role_id = ?", vendor.uuid(UUID.fromString(id)))
            assertEquals(204, call("DELETE", "/api/v1/roles/$id").status)
            assertEquals(404, call("GET", "/api/v1/roles/$id").status)
        }

        @Test
        fun `the permissions a role may be granted are the tenant permissions, with their parent and module`() {
            val items = call("GET", "/api/v1/permissions").body!!.get("items").elements()
            val read = items.single { it.get("name").stringValue() == "Identity.Roles.Read" }
            assertEquals("Identity.Roles", read.get("parent").stringValue())
            assertEquals("Identity", read.get("module").stringValue())
            assertTrue(items.none { it.get("name").stringValue().startsWith("Tenants.") }, "host permissions are not listed")
        }

        @Test
        fun `the role grants of a principal are its roles' permissions, and the administrator role makes it the administrator`() {
            val grants = IdentityRoleGrants(stores.assignments)
            val principal = UUID.randomUUID()
            val role = create("Viewers").body!!.get("id").stringValue()
            call("POST", "/api/v1/roles/$role/grants", mapOf("permissions" to listOf("Audit.AuditLogs.Read")))
            val vendor = SqlVendor.of(dataSource)

            fun assign(roleId: String) =
                jdbc.update(
                    "insert into eolent_identity_role_assignment (principal_id, role_id, tenant_id, created_at) values (?, ?, ?, ?)",
                    vendor.uuid(principal),
                    vendor.uuid(UUID.fromString(roleId)),
                    vendor.uuid(TENANT),
                    vendor.instant(Instant.now()),
                )
            assign(role)
            assertEquals(setOf(PermissionName("Audit.AuditLogs.Read")), grants.tenantGrants(TENANT, principal))
            assertFalse(grants.isTenantAdministrator(TENANT, principal))
            assertEquals(emptySet(), grants.tenantGrants(UUID.randomUUID(), principal), "another tenant's grants are its own")
            assign(administrator().get("id").stringValue())
            assertTrue(grants.isTenantAdministrator(TENANT, principal))
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }

/** What a test leaves behind is removed before the next, except what the seeds made (the administrator, its role). */
internal object IdentityTestData {
    fun clear(
        jdbc: JdbcTemplate,
        vendor: SqlVendor,
    ) {
        val admin = vendor.uuid(ADMIN.id)
        jdbc.update("delete from eolent_identity_department_member")
        jdbc.update("delete from eolent_identity_department")
        jdbc.update("delete from eolent_identity_role_assignment where principal_id <> ?", admin)
        jdbc.update("delete from eolent_identity_role_grant")
        jdbc.update("delete from eolent_identity_role where is_administrator = ?", false)
        jdbc.update("delete from eolent_identity_principal where id <> ?", admin)
        // The host side keeps what its seed made: the operators, the administrator role, the seed roles and their grants.
        val seeded = arrayOf(vendor.uuid(OPERATOR.id), vendor.uuid(HOST_ADMIN.id))
        jdbc.update("delete from eolent_identity_host_role_assignment where operator_id not in (?, ?)", *seeded)
        jdbc.update(
            "delete from eolent_identity_host_role_grant where role_id in (select id from eolent_identity_host_role " +
                "where is_administrator = ? and name not like 'seed:%')",
            false,
        )
        jdbc.update("delete from eolent_identity_host_role where is_administrator = ? and name not like 'seed:%'", false)
        jdbc.update("delete from eolent_identity_host_operator where id not in (?, ?)", *seeded)
    }
}
