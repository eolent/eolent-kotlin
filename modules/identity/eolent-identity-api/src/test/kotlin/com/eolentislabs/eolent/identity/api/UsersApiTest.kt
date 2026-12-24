package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.tenants.application.AdministratorRequest
import com.eolentislabs.eolent.tenants.application.CreateTenant
import com.eolentislabs.eolent.tenants.application.TenantService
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
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun JsonNode.items(): List<JsonNode> = (0 until size()).map { get(it) }

/** The users of a tenant, their roles and the tenant's administrators (hub spec/permissions.md section 2, ADR 0011). */
@SpringBootTest(classes = [IdentityTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class UsersApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val tenants: TenantService,
        private val assignments: com.eolentislabs.eolent.identity.application.RoleAssignments,
        private val dataSource: DataSource,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val patch = MediaType.parseMediaType("application/merge-patch+json")

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, SqlVendor.of(dataSource))
        }

        private class Answer(
            val status: Int,
            val body: JsonNode?,
            val etag: String?,
        ) {
            val code: String? get() = body?.get("code")?.stringValue()

            fun items(): List<Pair<String, String>> =
                body!!
                    .get(
                        "errors",
                    ).items()
                    .map { it.get("code").stringValue() to (it.get("pointer") ?: it.get("parameter")).stringValue() }
        }

        private fun call(
            method: String,
            path: String,
            body: Any? = null,
            caller: Caller = ROLE_MANAGER,
            ifMatch: String? = null,
            contentType: MediaType = MediaType.APPLICATION_JSON,
        ): Answer {
            val spec =
                client
                    .method(HttpMethod.valueOf(method))
                    .uri(path)
                    .headers {
                        it.setBearerAuth(tokens.issue(caller))
                        ifMatch?.let { tag -> it.set("If-Match", tag) }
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

        private fun invite(
            email: String,
            vararg roleIds: String,
            caller: Caller = ROLE_MANAGER,
        ): Answer = call("POST", "/api/v1/users", mapOf("email" to email, "roleIds" to roleIds.toList()), caller)

        private fun role(
            name: String,
            vararg permissions: String,
        ): String {
            val id = call("POST", "/api/v1/roles", mapOf("name" to name)).body!!.get("id").stringValue()
            if (permissions.isNotEmpty()) call("POST", "/api/v1/roles/$id/grants", mapOf("permissions" to permissions.toList()))
            return id
        }

        private fun administratorRole(): String =
            call(
                "GET",
                "/api/v1/roles",
            ).body!!.get("items").items().single { it.get("isAdministrator").booleanValue() }.get("id").stringValue()

        private fun user(id: String): JsonNode = call("GET", "/api/v1/users/$id", caller = ADMIN).body!!

        private fun roleIds(id: String): List<String> = user(id).get("roleIds").items().map { it.stringValue() }

        @Test
        fun `the seed made an active administrator, who holds every tenant permission`() {
            val admin = user(ADMIN.id.toString())
            assertEquals("admin@alpha.example", admin.get("email").stringValue())
            assertEquals("active", admin.get("status").stringValue())
            assertEquals("seed", admin.get("source").stringValue())
            assertEquals(listOf(administratorRole()), roleIds(ADMIN.id.toString()))
            val access = call("GET", "/api/v1/me/access", caller = ADMIN).body!!
            assertTrue("Identity.Users.AssignRoles" in access.get("permissions").items().map { it.stringValue() })
            assertEquals(ADMIN.id.toString(), access.get("userId").stringValue(), "the caller's own user record (hub ADR 0034)")
        }

        @Test
        fun `the seed makes the configuration the truth at every start`() {
            val id = UUID.randomUUID()
            val seeded = Caller(com.eolentislabs.eolent.kernel.security.PrincipalKind.USER, id, TENANT)

            fun seed(
                administrator: Boolean,
                vararg permissions: String,
            ) = com.eolentislabs.eolent.kernel.tenancy.TenantContext.inTenant(TENANT) {
                assignments.seed(id, "seeded@example.com", administrator, permissions.toList())
            }

            // What the seed gave: every active user also holds the Everyone role's permission, which the seed does not give.
            fun held() =
                call("GET", "/api/v1/me/access", caller = seeded)
                    .body!!
                    .get("permissions")
                    .items()
                    .map { it.stringValue() }
                    .filter { it != "Identity.People.Read" }
            seed(false, "Identity.Roles.Read", "Identity.Users.Read")
            assertEquals(listOf("Identity.Roles.Read", "Identity.Users.Read"), held())
            seed(false, "Identity.Users.Read")
            assertEquals(listOf("Identity.Users.Read"), held(), "a permission the configuration dropped is taken")
            seed(true)
            assertTrue("Identity.Users.AssignRoles" in held())
            seed(false, "Identity.Roles.Read")
            assertEquals(listOf("Identity.Roles.Read"), held(), "no longer an administrator")
        }

        @Test
        fun `an invitation makes an invited user with its roles, once per address whatever its case`() {
            val readers = role("Readers", "Identity.Roles.Read")
            val invited = invite("Ann@Example.com", readers)
            assertEquals(201, invited.status)
            val body = invited.body!!
            assertEquals("ann@example.com", body.get("email").stringValue())
            assertEquals("invited", body.get("status").stringValue())
            assertEquals("invited", body.get("source").stringValue())
            assertEquals(listOf(readers), body.get("roleIds").items().map { it.stringValue() })
            assertEquals("\"${body.get("version").stringValue()}\"", invited.etag)
            val again = invite("ANN@example.com")
            assertEquals(409, again.status)
            assertEquals("Identity.Users.EmailTaken", again.code)
            assertEquals("ann@example.com", again.body!!.get("email").stringValue())
            assertEquals(
                listOf("Eolent.Validation.Invalid" to "/email"),
                call("POST", "/api/v1/users", mapOf("email" to "not an address")).items(),
            )
            assertEquals(
                listOf("Eolent.Validation.Required" to "/email"),
                call("POST", "/api/v1/users", mapOf("displayName" to "x")).items(),
            )
        }

        @Test
        fun `a user is invited with roles the caller may give only, and an unknown role comes after the held check`() {
            val mighty = role("Mighty", "Identity.Roles.Read")
            // The role manager holds Identity.Roles.Read: the role is given. The administrator role is not (every permission).
            assertEquals(201, invite("bob@example.com", mighty).status)
            val refused = invite("carol@example.com", administratorRole())
            assertEquals(403, refused.status)
            assertEquals("Eolent.PermissionNotHeld", refused.code)
            val unknown = UUID.randomUUID().toString()
            assertEquals("Eolent.PermissionNotHeld", invite("carol@example.com", administratorRole(), unknown).code)
            assertEquals(listOf("Eolent.Validation.UnknownValue" to "/roleIds/1"), invite("carol@example.com", mighty, unknown).items())
            assertEquals(0, call("GET", "/api/v1/users?q=carol").body!!.get("items").size(), "nothing was invited")
        }

        @Test
        fun `a role id that names no role is a validation error at its place in the list`() {
            val readers = role("Readers", "Identity.Roles.Read")
            for (bad in listOf<String?>("", "not-a-uuid", null, UUID.randomUUID().toString())) {
                val answer = call("POST", "/api/v1/users", mapOf("email" to "carol@example.com", "roleIds" to listOf(readers, bad)))
                assertEquals(400, answer.status, "roleIds [.., $bad]")
                assertEquals("Eolent.Validation", answer.code)
                assertEquals(listOf("/roleIds/1"), answer.items().map { it.second }, "roleIds [.., $bad]")
            }
            assertEquals(0, call("GET", "/api/v1/users?q=carol").body!!.get("items").size(), "nothing was invited")
        }

        @Test
        fun `a null permission is a validation error at its place in the list`() {
            val id = role("Nothing", "Identity.Roles.Read")
            val answer = call("POST", "/api/v1/roles/$id/grants", mapOf("permissions" to listOf<String?>(null)))
            assertEquals(listOf("Eolent.Validation.Invalid" to "/permissions/0"), answer.items())
        }

        @Test
        fun `the list filters by status, searches, sorts and pages`() {
            val ids = (1..3).map { invite("user$it@example.com").body!!.get("id").stringValue() }
            call("POST", "/api/v1/users/${ids[1]}/actions/disable")

            fun list(query: String) = call("GET", "/api/v1/users?$query").body!!

            fun idsOf(query: String) = list(query).get("items").items().map { it.get("id").stringValue() }
            assertEquals(ids.reversed() + ADMIN.id.toString(), idsOf(""))
            assertEquals(listOf(ids[1]), idsOf("filter[status]=disabled"))
            assertEquals(listOf(ADMIN.id.toString()), idsOf("filter[status]=active"))
            assertEquals(listOf(ids[2]), idsOf("q=USER3"))
            assertEquals(400, call("GET", "/api/v1/users?filter[status]=gone").status)
            val first = list("limit=2&includeTotal=true&sort=createdAt")
            assertEquals(4, first.get("totalCount").intValue())
            val next = idsOf("limit=2&sort=createdAt&cursor=${first.get("nextCursor").stringValue()}")
            assertEquals(ids.subList(1, 3), next)
        }

        @Test
        fun `a display name changes with a current If-Match, null clears it, and a value that is not text is refused`() {
            val created = invite("dan@example.com")
            val path = "/api/v1/users/${created.body!!.get("id").stringValue()}"
            assertEquals(428, call("PATCH", path, mapOf("displayName" to "Dan"), caller = ADMIN, contentType = patch).status)
            val named = call("PATCH", path, mapOf("displayName" to " Dan "), ifMatch = created.etag, caller = ADMIN, contentType = patch)
            assertEquals("Dan", named.body!!.get("displayName").stringValue())
            assertNotEquals(created.etag, named.etag)
            assertEquals(
                412,
                call("PATCH", path, mapOf("displayName" to "x"), ifMatch = created.etag, caller = ADMIN, contentType = patch).status,
            )
            assertEquals(
                listOf("Eolent.Validation.Invalid" to "/displayName"),
                call("PATCH", path, mapOf("displayName" to 5), ifMatch = named.etag, caller = ADMIN, contentType = patch).items(),
            )
            val cleared = call("PATCH", path, mapOf("displayName" to null), ifMatch = named.etag, caller = ADMIN, contentType = patch)
            assertTrue(cleared.body!!.get("displayName").isNull)
        }

        @Test
        fun `a disabled user holds nothing, and enabling gives back what it had`() {
            val readers = role("Readers", "Identity.Roles.Read")
            val id = invite("eve@example.com", readers).body!!.get("id").stringValue()
            val eve = Caller(com.eolentislabs.eolent.kernel.security.PrincipalKind.USER, UUID.fromString(id), TENANT)
            assertEquals(200, call("GET", "/api/v1/roles", caller = eve).status)
            val disabled = call("POST", "/api/v1/users/$id/actions/disable")
            assertEquals("disabled", disabled.body!!.get("status").stringValue())
            assertEquals(
                disabled.body.get("version"),
                call("POST", "/api/v1/users/$id/actions/disable").body!!.get("version"),
                "nothing changed",
            )
            assertEquals(403, call("GET", "/api/v1/roles", caller = eve).status)
            assertEquals("invited", call("POST", "/api/v1/users/$id/actions/enable").body!!.get("status").stringValue())
            assertEquals(200, call("GET", "/api/v1/roles", caller = eve).status)
        }

        @Test
        fun `a role is given once and taken, and the administrator role only by one who holds every permission`() {
            val readers = role("Readers", "Identity.Roles.Read")
            val id = invite("fay@example.com").body!!.get("id").stringValue()
            val given = call("PUT", "/api/v1/users/$id/roles/$readers")
            assertEquals(
                listOf(readers),
                given.body!!
                    .get("roleIds")
                    .items()
                    .map { it.stringValue() },
            )
            assertEquals(given.etag, call("PUT", "/api/v1/users/$id/roles/$readers").etag, "giving it again changes nothing")
            assertEquals(204, call("DELETE", "/api/v1/users/$id/roles/$readers").status)
            assertEquals(204, call("DELETE", "/api/v1/users/$id/roles/$readers").status)
            assertEquals(emptyList(), roleIds(id))
            val admin = administratorRole()
            assertEquals("Eolent.PermissionNotHeld", call("PUT", "/api/v1/users/$id/roles/$admin").code)
            assertEquals(200, call("PUT", "/api/v1/users/$id/roles/$admin", caller = ADMIN).status)
            assertEquals(
                "Eolent.PermissionNotHeld",
                call("DELETE", "/api/v1/users/$id/roles/$admin").code,
                "a role manager does not demote",
            )
            assertEquals(404, call("PUT", "/api/v1/users/$id/roles/${UUID.randomUUID()}").status)
            assertEquals(404, call("PUT", "/api/v1/users/${UUID.randomUUID()}/roles/$readers").status)
        }

        @Test
        fun `two concurrent changes of one user both answer, and neither is a lost race`() {
            repeat(5) { round ->
                val readers = role("Racers $round", "Identity.Roles.Read")
                val id = invite("racer$round@example.com", readers).body!!.get("id").stringValue()
                val start = java.util.concurrent.CountDownLatch(1)
                val statuses = java.util.concurrent.ConcurrentLinkedQueue<Int>()
                val requests =
                    listOf("POST" to "/api/v1/users/$id/actions/disable", "DELETE" to "/api/v1/users/$id/roles/$readers")
                val threads =
                    requests.map { (method, path) ->
                        Thread.ofVirtual().start {
                            start.await()
                            statuses += call(method, path).status
                        }
                    }
                start.countDown()
                threads.forEach { it.join() }
                assertEquals(setOf(200, 204), statuses.toSet(), "round $round: $statuses")
                assertEquals("disabled", user(id).get("status").stringValue())
                assertEquals(emptyList(), roleIds(id))
            }
        }

        @Test
        fun `the last administrator who can act is neither disabled nor demoted`() {
            val admin = administratorRole()
            val self = ADMIN.id.toString()
            assertEquals("Identity.Roles.LastAdministrator", call("DELETE", "/api/v1/users/$self/roles/$admin", caller = ADMIN).code)
            assertEquals("Identity.Roles.LastAdministrator", call("POST", "/api/v1/users/$self/actions/disable", caller = ADMIN).code)
            // An invited administrator cannot act yet: the active one still may not leave.
            val invited = invite("gil@example.com").body!!.get("id").stringValue()
            call("PUT", "/api/v1/users/$invited/roles/$admin", caller = ADMIN)
            assertEquals("Identity.Roles.LastAdministrator", call("POST", "/api/v1/users/$self/actions/disable", caller = ADMIN).code)
            // A user manager who does not hold every tenant permission neither disables nor enables an administrator.
            val refused = call("POST", "/api/v1/users/$invited/actions/disable")
            assertEquals("Eolent.PermissionNotHeld", refused.code)
            assertEquals("invited", user(invited).get("status").stringValue(), "nothing changed")
            assertEquals(200, call("POST", "/api/v1/users/$invited/actions/disable", caller = ADMIN).status)
            assertEquals("Eolent.PermissionNotHeld", call("POST", "/api/v1/users/$invited/actions/enable").code)
            assertEquals(200, call("POST", "/api/v1/users/$invited/actions/enable", caller = ADMIN).status)
            // The invited one may leave, the active one stays.
            assertEquals(204, call("DELETE", "/api/v1/users/$invited/roles/$admin", caller = ADMIN).status)
            assertEquals(listOf(admin), roleIds(self))
        }

        @Test
        fun `a new tenant with an administrator's address gets that administrator, and the address leaves the tenants module`() {
            val tenant = tenants.create(CreateTenant("gamma", "Gamma", AdministratorRequest("Boss@Gamma.example")))
            dispatcher.dispatchDue()
            val rows =
                jdbc.queryForList(
                    "select p.email, p.status, r.is_administrator from eolent_identity_principal p " +
                        "join eolent_identity_role_assignment a on a.principal_id = p.id join eolent_identity_role r on r.id = a.role_id " +
                        "where p.tenant_id = ?",
                    SqlVendor.of(dataSource).uuid(tenant.id),
                )
            assertEquals(1, rows.size)
            assertEquals("boss@gamma.example", rows[0]["email"])
            assertEquals("invited", rows[0]["status"])
            assertEquals(
                0,
                jdbc.queryForObject("select count(*) from eolent_tenant_pending_administrator", Int::class.java),
                "the handover is complete",
            )
        }

        @Test
        fun `a host operator invites the administrator of a tenant, and the act is in the tenant's audit log`() {
            val path = "/api/v1/tenants/$TENANT/administrators"
            assertEquals(204, call("POST", path, mapOf("email" to "new.boss@alpha.example"), OPERATOR).status)
            val boss =
                call("GET", "/api/v1/users?q=new.boss", caller = ADMIN)
                    .body!!
                    .get("items")
                    .items()
                    .single()
            assertEquals(listOf(administratorRole()), boss.get("roleIds").items().map { it.stringValue() })
            assertEquals(
                404,
                call("POST", "/api/v1/tenants/${UUID.randomUUID()}/administrators", mapOf("email" to "x@example.com"), OPERATOR).status,
            )
            assertEquals(403, call("POST", path, mapOf("email" to "x@example.com"), ROLE_MANAGER).status, "a tenant user cannot")
            assertEquals(listOf("Eolent.Validation.Required" to "/email"), call("POST", path, mapOf<String, String>(), OPERATOR).items())
            dispatcher.dispatchDue()
            // A refused call of another test (a denied entry) is of kind action too, and has no action of its own.
            val actions =
                call(
                    "GET",
                    "/api/v1/audit-logs?filter[kind]=action",
                    caller = ADMIN,
                ).body!!.get("items").items().mapNotNull { it.get("action")?.stringValue() }
            assertTrue("invite-administrator" in actions, actions.toString())
            assertFalse(boss.get("status").stringValue() == "active")
            assertNull(boss.get("lastSeenAt").takeUnless { it.isNull })
        }

        @Test
        fun `two invitations of one administrator arriving together both succeed and make one user`() {
            val path = "/api/v1/tenants/$TENANT/administrators"
            repeat(ROUNDS) { round ->
                val email = "together.$round@alpha.example"
                val statuses =
                    java.util.concurrent.Executors.newFixedThreadPool(PARALLEL).use { pool ->
                        pool
                            .invokeAll(
                                (1..PARALLEL).map {
                                    java.util.concurrent.Callable {
                                        call(
                                            "POST",
                                            path,
                                            mapOf("email" to email),
                                            OPERATOR,
                                        ).status
                                    }
                                },
                            ).map { it.get() }
                    }
                assertEquals(List(PARALLEL) { 204 }, statuses, email)
                val found = call("GET", "/api/v1/users?q=together.$round", caller = ADMIN).body!!.get("items").items()
                assertEquals(1, found.size, email)
                assertEquals(
                    listOf(administratorRole()),
                    found
                        .single()
                        .get("roleIds")
                        .items()
                        .map { it.stringValue() },
                )
            }
        }

        companion object {
            private const val PARALLEL = 4
            private const val ROUNDS = 3

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
