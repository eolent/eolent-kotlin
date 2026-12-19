package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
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

private fun JsonNode.items(): List<JsonNode> = (0 until size()).map { get(it) }

/** The reset of one person's sign-in (hub ADR 0037, `spec/permissions.md` section 2), guarded like a grant, on a real database. */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["eolent.identity.sign-in.principal-cache-duration=0s"],
)
@AutoConfigureRestTestClient
class ResetSignInApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val vendor by lazy { SqlVendor.of(dataSource) }

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, vendor)
            jdbc.update("delete from eolent_outbox where type like 'identity.user.%'")
        }

        private class Answer(
            val status: Int,
            val body: JsonNode?,
        ) {
            val code: String? get() = body?.get("code")?.stringValue()
        }

        private fun call(
            method: String,
            path: String,
            body: Any? = null,
            caller: Caller = ADMIN,
        ): Answer {
            val spec = client.method(HttpMethod.valueOf(method)).uri(path).headers { it.setBearerAuth(tokens.issue(caller)) }
            val result =
                (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return Answer(result.status.value(), result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree))
        }

        private fun access(token: String): Int =
            client
                .get()
                .uri("/api/v1/me/access")
                .headers { it.setBearerAuth(token) }
                .exchange()
                .returnResult(String::class.java)
                .status
                .value()

        private fun reset(
            id: String,
            email: String? = null,
            caller: Caller = ADMIN,
        ) = call("POST", "/api/v1/users/$id/actions/reset-sign-in", email?.let { mapOf("email" to it) }, caller)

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
            ).body!!.get("items").items().first { it.get("isAdministrator").booleanValue() }.get("id").stringValue()

        /** An invited user who signed in with the verified [email]: active, bound to the provider's [subject]. */
        private fun active(
            email: String,
            vararg roles: String,
            subject: String = "sub-${UUID.randomUUID()}",
        ): String {
            val id = call("POST", "/api/v1/users", mapOf("email" to email)).body!!.get("id").stringValue()
            roles.forEach { assertEquals(200, call("PUT", "/api/v1/users/$id/roles/$it").status) }
            assertEquals(200, access(providerToken(subject, email, verified = true)))
            return id
        }

        private fun user(id: String): JsonNode = call("GET", "/api/v1/users/$id").body!!

        private fun roleIds(id: String): List<String> = user(id).get("roleIds").items().map { it.stringValue() }

        private fun events(
            id: String,
            emailChanged: Boolean,
        ): Int =
            jdbc.queryForObject(
                "select count(*) from eolent_outbox where type = 'identity.user.sign-in-reset' and json like ? and json like ?",
                Int::class.java,
                "%$id%",
                "%\"emailChanged\":$emailChanged%",
            )!!

        private fun binding(id: String) =
            jdbc.queryForMap("select issuer, subject, email from eolent_identity_principal where id = ?", vendor.uuid(UUID.fromString(id)))

        @Test
        fun `a new address by an administrator - invited again, same id and roles, audited, accepted by the new one`() {
            val clerk = role("Clerk")
            val subject = "ann-${UUID.randomUUID()}"
            val id = active("ann@alpha.example", clerk, subject = subject)

            val answer = reset(id, " Ann.New@Alpha.Example ")

            assertEquals(200, answer.status)
            assertEquals("invited", answer.body!!.get("status").stringValue())
            assertEquals("ann.new@alpha.example", answer.body.get("email").stringValue())
            assertEquals(listOf(clerk), roleIds(id))
            assertEquals(null, binding(id)["issuer"])
            assertEquals(null, binding(id)["subject"])
            assertEquals(1, events(id, emailChanged = true))
            dispatcher.dispatchDue()
            val entries = call("GET", "/api/v1/audit-logs?filter[resource.id]=$id&sort=occurredAt").body!!.get("items").items()
            val last = entries.last().toString()
            listOf("ann@alpha.example", "ann.new@alpha.example", PROVIDER, subject).forEach {
                assertTrue(it in last, "$it is in $last")
            }

            // The token the person had no longer gets in (its address is not the user's now), the new address does.
            assertEquals(401, access(providerToken(subject, "ann@alpha.example", verified = true)))
            assertEquals(401, access(providerToken(subject)))
            val again = "ann-again-${UUID.randomUUID()}"
            assertEquals(200, access(providerToken(again, "ann.new@alpha.example", verified = true)))
            assertEquals("active", user(id).get("status").stringValue())
            assertEquals(listOf(clerk), roleIds(id))
            assertEquals(again, binding(id)["subject"])
        }

        @Test
        fun `without an address the user keeps it, and the old token with its verified address is let in`() {
            val subject = "bea-${UUID.randomUUID()}"
            val id = active("bea@alpha.example", subject = subject)
            assertEquals(200, reset(id).status)
            assertEquals(1, events(id, emailChanged = false))
            assertEquals("bea@alpha.example", user(id).get("email").stringValue())
            assertEquals(200, access(providerToken(subject, "bea@alpha.example", verified = true)))
        }

        @Test
        fun `an old administrator is reset with a new address and signs in as the same administrator`() {
            val admin = administratorRole()
            val id = active("old.boss@alpha.example", admin)
            assertEquals(200, reset(id, "new.boss@alpha.example").status)
            assertEquals(200, access(providerToken("boss-new-${UUID.randomUUID()}", "new.boss@alpha.example", verified = true)))
            assertEquals(listOf(admin), roleIds(id))
            assertEquals("active", user(id).get("status").stringValue())
        }

        @Test
        fun `only an administrator gives a new address, and a caller holds every permission of the roles`() {
            val plain = active("cid@alpha.example")
            // ROLE_MANAGER holds the reset permission but is no administrator.
            assertEquals("Eolent.PermissionNotHeld", reset(plain, "cid2@alpha.example", ROLE_MANAGER).code)
            assertEquals("cid@alpha.example", user(plain).get("email").stringValue(), "nothing changed")
            assertEquals(200, reset(plain, caller = ROLE_MANAGER).status, "without an address it needs no more")

            val admin = active("dee@alpha.example", administratorRole())
            assertEquals("Eolent.PermissionNotHeld", reset(admin, caller = ROLE_MANAGER).code)
            // One permission of the user's role that the caller does not hold.
            val special = role("Special", "Identity.Users.Update")
            val holder = active("eli@alpha.example", special)
            assertEquals("Eolent.PermissionNotHeld", reset(holder, caller = ROLE_MANAGER).code)
            assertEquals("active", user(holder).get("status").stringValue())
            assertEquals(200, reset(holder).status)
        }

        @Test
        fun `409 for oneself, a disabled user, the last administrator and a taken address`() {
            assertEquals("Identity.Users.ResetSelf", reset(ADMIN.id.toString()).code)

            val disabled = active("fay@alpha.example")
            assertEquals(200, call("POST", "/api/v1/users/$disabled/actions/disable").status)
            assertEquals("Identity.Users.ResetDisabled", reset(disabled).code)
            assertEquals("disabled", user(disabled).get("status").stringValue())

            active("gus@alpha.example")
            val taken = active("hal@alpha.example")
            assertEquals("Identity.Users.EmailTaken", reset(taken, "gus@alpha.example").code)
            assertEquals("active", user(taken).get("status").stringValue())
            assertEquals("hal@alpha.example", user(taken).get("email").stringValue())

            // The seeded administrator is the only active one: somebody who holds everything cannot reset them.
            val everything =
                call("GET", "/api/v1/permissions")
                    .body!!
                    .get("items")
                    .items()
                    .map { it.get("name").stringValue() }
            val all = role("Everything", *everything.toTypedArray())
            val caller = active("ivy@alpha.example", all)
            val answer = reset(ADMIN.id.toString(), caller = Caller(PrincipalKind.USER, UUID.fromString(caller), TENANT))
            assertEquals("Identity.Roles.LastAdministrator", answer.code)
            assertEquals("active", user(ADMIN.id.toString()).get("status").stringValue())
            assertEquals(0, events(ADMIN.id.toString(), emailChanged = false))
        }

        @Test
        fun `the description declares the 409 and the four codes the operation answers`() {
            val description = call("GET", "/openapi/v1.json").body!!
            val operation = description.at("/paths/~1api~1v1~1users~1{userId}~1actions~1reset-sign-in/post")
            // Declaring the 409 keeps the success response and its body.
            assertTrue(operation.at("/responses/200/content/application~1json/schema").size() > 0)
            val declared = operation.at("/responses/409")
            assertEquals("Problem", declared.at("/content/application~1problem+json/schema/\$ref").stringValue().substringAfterLast('/'))
            val codes =
                listOf(
                    "Identity.Users.ResetSelf",
                    "Identity.Users.ResetDisabled",
                    "Identity.Roles.LastAdministrator",
                    "Identity.Users.EmailTaken",
                )
            codes.forEach { assertTrue(declared.get("description").stringValue().contains(it), "the 409 names $it") }
            // Every status the operation answers is declared: the refusals the test above provokes are the declared codes.
            assertEquals(
                setOf("403", "409"),
                operation
                    .get("responses")
                    .propertyNames()
                    .toSet()
                    .intersect(setOf("403", "409")),
            )
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
