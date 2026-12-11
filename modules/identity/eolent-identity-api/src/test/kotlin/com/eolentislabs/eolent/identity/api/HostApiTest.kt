package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.application.HostAccess
import com.eolentislabs.eolent.identity.application.HostOperatorEntry
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val OPS = "/api/v1/host/operators"
private const val ROLES = "/api/v1/host/roles"

private fun JsonNode.all(): List<JsonNode> = (0 until size()).map { get(it) }

/** The operators of the deployment, its host roles and their grants (hub ADR 0011), on a real database. */
@SpringBootTest(classes = [IdentityTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class HostApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
        private val access: HostAccess,
    ) {
        private val mapper = JsonMapper.builder().build()

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, SqlVendor.of(dataSource))
        }

        private class Answer(
            val status: Int,
            val body: JsonNode?,
        ) {
            val code: String? get() = body?.get("code")?.stringValue()

            fun items(): List<Pair<String, String>> =
                body!!.get("errors").all().map { it.get("code").stringValue() to it.get("pointer").stringValue() }
        }

        private fun call(
            method: String,
            path: String,
            body: Any? = null,
            caller: Caller = HOST_ADMIN,
            token: String? = null,
        ): Answer {
            val spec =
                client
                    .method(HttpMethod.valueOf(method))
                    .uri(path)
                    .headers { it.setBearerAuth(token ?: tokens.issue(caller)) }
            val result =
                (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return Answer(result.status.value(), result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree))
        }

        private fun operator(subject: String): String =
            call("POST", "$OPS", mapOf("issuer" to PROVIDER, "subject" to subject))
                .body!!
                .get("id")
                .stringValue()

        private fun role(
            name: String,
            vararg permissions: String,
        ): String {
            val id = call("POST", "$ROLES", mapOf("name" to name)).body!!.get("id").stringValue()
            if (permissions.isNotEmpty()) {
                assertEquals(200, call("POST", "$ROLES/$id/grants", mapOf("permissions" to permissions.toList())).status)
            }
            return id
        }

        private fun administratorRole(): JsonNode =
            call("GET", "$ROLES")
                .body!!
                .get("items")
                .all()
                .single { it.get("isAdministrator").booleanValue() }

        /** An operator's own token from the identity provider: no tenant claim. */
        private fun operatorToken(subject: String) = providerToken(subject, tenant = null)

        @Test
        fun `the host administrator role holds every host permission and is neither changed nor deleted`() {
            val admin = administratorRole()
            val permissions = admin.get("permissions").all().map { it.stringValue() }
            assertTrue(permissions.containsAll(listOf("Identity.HostRoles.Manage", "Identity.TenantAdministrators.Invite")), "$permissions")
            val id = admin.get("id").stringValue()
            assertEquals("Identity.HostRoles.SystemRole", call("DELETE", "$ROLES/$id").code)
            assertEquals(
                "Identity.HostRoles.SystemRole",
                call("POST", "$ROLES/$id/grants", mapOf("permissions" to listOf("Identity.HostRoles.Manage"))).code,
            )
            assertEquals("Identity.HostRoles.NameTaken", call("POST", "$ROLES", mapOf("name" to "host ADMINISTRATOR")).code)
            assertEquals(
                "Identity.HostRoles.NameTaken",
                call("POST", "$ROLES", mapOf("name" to "Seed:${HOST_ADMIN.id}")).code,
                "the seed's",
            )
        }

        @Test
        fun `an operator is registered by its issuer and subject, once`() {
            val subject = "op-${UUID.randomUUID()}"
            val created = call("POST", "$OPS", mapOf("issuer" to PROVIDER, "subject" to subject, "displayName" to " Olga "))
            assertEquals(201, created.status)
            assertEquals("active", created.body!!.get("status").stringValue())
            assertEquals("Olga", created.body.get("displayName").stringValue())
            assertEquals(0, created.body.get("roleIds").size())
            val again = call("POST", "$OPS", mapOf("issuer" to PROVIDER, "subject" to subject))
            assertEquals(409 to "Identity.HostOperators.AlreadyExists", again.status to again.code)
            assertEquals(
                listOf("Eolent.Validation.Required" to "/issuer", "Eolent.Validation.Required" to "/subject"),
                call("POST", "$OPS", mapOf("subject" to " ")).items(),
            )
            assertEquals(403, call("GET", "$OPS", caller = OPERATOR).status, "the operator may only invite")
            assertEquals(403, call("GET", "$OPS", caller = ADMIN).status, "a tenant user is no host principal")
        }

        @Test
        fun `a host role takes host permissions only, is given and taken, and is deleted once nobody holds it`() {
            val roleId = role("Support", "Identity.TenantAdministrators.Invite")
            assertEquals(
                listOf("Eolent.Validation.UnknownValue" to "/permissions/0"),
                call("POST", "$ROLES/$roleId/grants", mapOf("permissions" to listOf("Identity.Users.Read"))).items(),
                "a tenant permission is not part of a host role",
            )
            val id = operator("sam-${UUID.randomUUID()}")
            val assigned = call("PUT", "$OPS/$id/roles/$roleId")
            assertEquals(
                listOf(roleId),
                assigned.body!!
                    .get("roleIds")
                    .all()
                    .map { it.stringValue() },
            )
            assertEquals("Identity.HostRoles.InUse", call("DELETE", "$ROLES/$roleId").code)
            assertEquals(204, call("DELETE", "$OPS/$id/roles/$roleId").status)
            assertEquals(204, call("DELETE", "$ROLES/$roleId/grants/Identity.TenantAdministrators.Invite").status)
            assertEquals(204, call("DELETE", "$ROLES/$roleId").status)
            assertEquals(404, call("DELETE", "$ROLES/$roleId").status)
        }

        @Test
        fun `an operator signs in with its provider's token and gives only what it holds`() {
            val managers = role("Role managers", "Identity.HostRoles.Manage")
            val subject = "mia-${UUID.randomUUID()}"
            val id = operator(subject)
            assertEquals(403, call("GET", "$ROLES", token = operatorToken(subject)).status, "signed in, holding nothing yet")
            call("PUT", "$OPS/$id/roles/$managers")
            val token = operatorToken(subject)
            assertEquals(200, call("GET", "$ROLES", token = token).status)
            val other = role("Operator managers")
            val operators = mapOf("permissions" to listOf("Identity.HostOperators.Manage"))
            val refused = call("POST", "$ROLES/$other/grants", operators, token = token)
            assertEquals(403 to "Eolent.PermissionNotHeld", refused.status to refused.code)
            val admin = administratorRole().get("id").stringValue()
            assertEquals("Eolent.PermissionNotHeld", call("PUT", "$OPS/$id/roles/$admin", token = token).code)
            assertEquals("Eolent.PermissionNotHeld", call("DELETE", "$OPS/${HOST_ADMIN.id}/roles/$admin", token = token).code)
            assertEquals(401, call("GET", "$ROLES", token = operatorToken("nobody-${UUID.randomUUID()}")).status)
        }

        private fun tenant(): UUID {
            val slug = "report-${UUID.randomUUID().toString().take(8)}"
            val id = call("POST", "/api/v1/tenants", mapOf("slug" to slug, "name" to slug)).body!!.get("id").stringValue()
            dispatcher.dispatchDue()
            return UUID.fromString(id)
        }

        private fun administratorOf(tenantId: UUID): String =
            call("GET", "/api/v1/tenants/$tenantId").body!!.get("administrator").stringValue()

        private fun setStatus(
            tenantId: UUID,
            status: String,
        ) {
            val sql = "update eolent_identity_principal set status = ? where tenant_id = ?"
            assertEquals(1, jdbc.update(sql, status, SqlVendor.of(dataSource).uuid(tenantId)))
        }

        @Test
        fun `the tenants say whether they have an administrator, and only their own`() {
            val omega = tenant()
            val sigma = tenant()
            assertEquals("none", administratorOf(omega))

            // An invitation of one tenant is not the other's.
            val invite = call("POST", "/api/v1/tenants/$omega/administrators", mapOf("email" to "boss@omega.example"))
            assertEquals(204, invite.status)
            assertEquals("invited", administratorOf(omega))
            assertEquals("none", administratorOf(sigma))

            // The administrator can act once active, and cannot once disabled. The list says what the read of one says.
            setStatus(omega, "active")
            assertEquals("active", administratorOf(omega))
            val listed =
                call("GET", "/api/v1/tenants?limit=200").body!!.get("items").all().associate {
                    UUID.fromString(it.get("id").stringValue()) to it.get("administrator").stringValue()
                }
            assertEquals("active", listed[omega])
            assertEquals("none", listed[sigma])

            setStatus(omega, "disabled")
            assertEquals("none", administratorOf(omega))
        }

        @Test
        fun `a disabled operator is refused at once and holds nothing`() {
            val managers = role("Readers", "Identity.HostRoles.Manage")
            val subject = "dan-${UUID.randomUUID()}"
            val id = operator(subject)
            call("PUT", "$OPS/$id/roles/$managers")
            val token = operatorToken(subject)
            assertEquals(200, call("GET", "$ROLES", token = token).status)
            assertEquals("disabled", call("POST", "$OPS/$id/actions/disable").body!!.get("status").stringValue())
            assertEquals(401, call("GET", "$ROLES", token = token).status)
            assertEquals("active", call("POST", "$OPS/$id/actions/enable").body!!.get("status").stringValue())
            assertEquals(200, call("GET", "$ROLES", token = token).status)
        }

        @Test
        fun `the deployment keeps an active host administrator`() {
            val admin = administratorRole().get("id").stringValue()
            assertEquals("Identity.HostRoles.LastAdministrator", call("POST", "$OPS/${HOST_ADMIN.id}/actions/disable").code)
            assertEquals("Identity.HostRoles.LastAdministrator", call("DELETE", "$OPS/${HOST_ADMIN.id}/roles/$admin").code)
            val second = operator("second-${UUID.randomUUID()}")
            call("PUT", "$OPS/$second/roles/$admin")
            assertEquals(200, call("POST", "$OPS/$second/actions/disable").status, "another one stays")
            assertEquals("Identity.HostRoles.LastAdministrator", call("POST", "$OPS/${HOST_ADMIN.id}/actions/disable").code)
            assertEquals(200, call("POST", "$OPS/$second/actions/enable").status)
            assertEquals(204, call("DELETE", "$OPS/$second/roles/$admin").status)
        }

        @Test
        fun `a role deleted while it is given leaves no assignment behind`() {
            val id = operator("race-${UUID.randomUUID()}")
            repeat(ROUNDS) {
                val roleId = role("Race $it")
                val statuses =
                    java.util.concurrent.Executors.newFixedThreadPool(2).use { pool ->
                        listOf(
                            pool.submit(java.util.concurrent.Callable { call("PUT", "$OPS/$id/roles/$roleId").status }),
                            pool.submit(java.util.concurrent.Callable { call("DELETE", "$ROLES/$roleId").status }),
                        ).map { it.get() }
                    }
                // Either the role was given first (the delete finds it held) or deleted first (the assignment finds it gone).
                assertTrue(statuses == listOf(200, 409) || statuses == listOf(404, 204), "$statuses")
                call("DELETE", "$OPS/$id/roles/$roleId")
            }
            assertEquals(
                0,
                jdbc.queryForObject(
                    "select count(*) from eolent_identity_host_role_assignment a " +
                        "where not exists (select 1 from eolent_identity_host_role r where r.id = a.role_id)",
                    Int::class.java,
                ),
            )
        }

        @Test
        fun `the bootstrap creates the first host administrators only while there is no operator`() {
            jdbc.update("delete from eolent_identity_host_role_assignment")
            jdbc.update("delete from eolent_identity_host_operator")
            try {
                val subject = "first-${UUID.randomUUID()}"
                access.bootstrap(listOf(HostOperatorEntry(PROVIDER, subject, "First")))
                access.bootstrap(listOf(HostOperatorEntry(PROVIDER, "second-${UUID.randomUUID()}")))
                assertEquals(1, jdbc.queryForObject("select count(*) from eolent_identity_host_operator", Int::class.java))
                assertEquals(
                    1,
                    jdbc.queryForObject(
                        "select count(*) from eolent_identity_host_role_assignment a " +
                            "join eolent_identity_host_role r on r.id = a.role_id " +
                            "where r.is_administrator = ?",
                        Int::class.java,
                        true,
                    ),
                )
                assertEquals(200, call("GET", "$OPS", token = operatorToken(subject)).status)
            } finally {
                jdbc.update("delete from eolent_identity_host_role_assignment")
                jdbc.update("delete from eolent_identity_host_operator")
                val invite = listOf("Identity.TenantAdministrators.Invite")
                access.seed(OPERATOR.id, HostOperatorEntry(OwnTokenIssuer.ISSUER, OPERATOR.id.toString()), false, invite)
                access.seed(HOST_ADMIN.id, HostOperatorEntry(OwnTokenIssuer.ISSUER, HOST_ADMIN.id.toString()), true, emptyList())
            }
        }

        companion object {
            private const val ROUNDS = 5

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
