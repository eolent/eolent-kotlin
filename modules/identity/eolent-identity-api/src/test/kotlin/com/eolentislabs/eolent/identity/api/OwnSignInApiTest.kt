package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val BUILT_IN = UUID.fromString("7c2a1f0e-4c1f-4d9a-9a70-2b3e8f1d6c11")
private const val OWNER = "owner@own.example"
private const val AUDIENCE = "own-api"
private const val KEY = "a test key of at least thirty-two bytes for HS256"

private fun person(account: UUID): Caller = Caller(PrincipalKind.USER, account, BUILT_IN)

/** The database of the application that signs its users in itself. */
object OwnSignInDatabase : DatabaseOfItsOwn()

/**
 * An application whose own sign-in is the issuer of its tokens, under a production profile: its people are persons of
 * that issuer like those of an identity provider, so they are invited by e-mail and bound by the verified address.
 * No principal id issuer and no development seed, both of which a production host refuses.
 */
@SpringBootTest(
    classes = [WithoutTenantsApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.autoconfigure.exclude=com.eolentislabs.eolent.tenants.api.TenantsAutoConfiguration",
        "eolent.jwt.audience=$AUDIENCE",
        "eolent.tenancy.mode=single",
        "eolent.tenancy.built-in-tenant-id=7c2a1f0e-4c1f-4d9a-9a70-2b3e8f1d6c11",
        "eolent.tenancy.built-in-tenant-name=Own",
        "eolent.identity.bootstrap.tenant-administrators[0]=$OWNER",
        "eolent.identity.sign-in.principal-id-issuers=",
        "eolent.identity.sign-in.auto-provision=false",
        "eolent.identity.host-seed=",
        "eolent.identity.seed=",
    ],
)
@ActiveProfiles("production")
@AutoConfigureRestTestClient
class OwnSignInApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
    ) {
        private val mapper = JsonMapper.builder().build()

        /** The token the application's login would give the account [id] with the address [email]. */
        private fun login(
            id: UUID,
            email: String,
            verified: Boolean = true,
        ): String = tokens.issue(person(id), false, email, verified)

        private fun call(
            method: String,
            path: String,
            token: String,
            body: Any? = null,
        ): Pair<Int, JsonNode?> {
            val spec = client.method(HttpMethod.valueOf(method)).uri(path).headers { it.setBearerAuth(token) }
            val result =
                (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return result.status.value() to result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree)
        }

        private val owner = login(OWNER_ACCOUNT, OWNER)

        /** Creates a role that may read users, and invites [email] with it; answers the user's id. */
        private fun invite(email: String): String {
            val (created, role) = call("POST", "/api/v1/roles", owner, mapOf("name" to "Readers ${UUID.randomUUID()}"))
            assertEquals(201, created, role.toString())
            val roleId = role!!.get("id").stringValue()
            val grants = mapOf("permissions" to listOf("Identity.Users.Read"))
            assertTrue(call("POST", "/api/v1/roles/$roleId/grants", owner, grants).first in 200..204)
            val (status, user) = call("POST", "/api/v1/users", owner, mapOf("email" to email, "roleIds" to listOf(roleId)))
            assertEquals(201, status, user.toString())
            return user!!.get("id").stringValue()
        }

        private fun status(userId: String): String = call("GET", "/api/v1/users/$userId", owner).second!!.get("status").stringValue()

        private fun permissions(body: JsonNode): List<String> =
            body.get("permissions").let { list -> (0 until list.size()).map { list.get(it).stringValue() } }

        @Test
        fun `an invited person signs in with the application's own token and holds the roles given`() {
            val id = invite("ann@own.example")
            val account = UUID.randomUUID()
            val (status, access) = call("GET", "/api/v1/me/access", login(account, "Ann@Own.example"))
            assertEquals(200, status, access.toString())
            // The role given, and what the Everyone role gives every user.
            assertEquals(listOf("Identity.People.Read", "Identity.Users.Read"), permissions(access!!).sorted())
            assertEquals(BUILT_IN.toString(), access.get("tenantId").stringValue())
            assertEquals("active", status(id))
            // Bound to the account: a second account with the same address is another person, and is refused.
            assertEquals(401, call("GET", "/api/v1/me/access", login(UUID.randomUUID(), "ann@own.example")).first)
        }

        @Test
        fun `a person who was not invited is refused`() {
            assertEquals(401, call("GET", "/api/v1/me/access", login(UUID.randomUUID(), "stranger@own.example")).first)
        }

        @Test
        fun `an account whose address is not verified is not bound`() {
            val id = invite("bea@own.example")
            val account = UUID.randomUUID()
            assertEquals(401, call("GET", "/api/v1/me/access", login(account, "bea@own.example", verified = false)).first)
            assertEquals("invited", status(id))
            assertEquals(200, call("GET", "/api/v1/me/access", login(account, "bea@own.example")).first)
        }

        @Test
        fun `a disabled user is refused`() {
            val id = invite("cid@own.example")
            val token = login(UUID.randomUUID(), "cid@own.example")
            assertEquals(200, call("GET", "/api/v1/me/access", token).first)
            assertEquals(200, call("POST", "/api/v1/users/$id/actions/disable", owner).first)
            assertEquals(401, call("GET", "/api/v1/me/access", token).first)
        }

        @Test
        fun `a token of the key for another audience or none is refused, and a user id as subject names nobody`() {
            val id = invite("dan@own.example")
            val account = person(UUID.randomUUID())
            val none = OwnTokenIssuer(KEY, Clock.systemUTC())
            val other = OwnTokenIssuer(KEY, Clock.systemUTC(), audience = "another-api")
            for (issuer in listOf(none, other)) {
                assertEquals(401, call("GET", "/api/v1/me/access", issuer.issue(account, false, "dan@own.example", true)).first)
            }
            assertEquals("invited", status(id))
            // Without principal id issuers, the id of a user as `sub` is just an unknown account.
            val asUser = tokens.issue(person(UUID.fromString(id)), false)
            assertEquals(401, call("GET", "/api/v1/me/access", asUser).first)
        }

        companion object {
            private val OWNER_ACCOUNT: UUID = UUID.randomUUID()

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = OwnSignInDatabase.register(registry)
        }
    }
