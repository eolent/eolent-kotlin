package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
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
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The key the tests' tokens are signed with (src/test/resources/application.properties). */
private const val SECRET = "a test key of at least thirty-two bytes for HS256"

/** An identity provider's issuer: its tokens' subject is the provider's own id of the person. */
internal const val PROVIDER = "https://idp.example"

/** A token of the identity provider, signed with the tests' key; [tenant] null leaves the tenant claim out. */
internal fun providerToken(
    subject: String,
    email: String? = null,
    verified: Boolean = false,
    tenant: String? = TENANT.toString(),
    name: String? = null,
    extra: Map<String, Any> = emptyMap(),
    issuer: String = PROVIDER,
    lifetimeSeconds: Long = 3600,
): String {
    val now = Instant.now()
    val claims =
        JWTClaimsSet
            .Builder()
            .issuer(issuer)
            .subject(subject)
            .issueTime(Date.from(now))
            .expirationTime(Date.from(now.plusSeconds(lifetimeSeconds)))
            .claim("email_verified", verified)
            .apply {
                email?.let { claim("email", it) }
                tenant?.let { claim("tenant_id", it) }
                name?.let { claim("name", it) }
                extra.forEach { (key, value) -> claim(key, value) }
            }.build()
    return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims).apply { sign(MACSigner(SECRET.toByteArray())) }.serialize()
}

/** Sign-in: a person of the identity provider becomes a user of the tenant the token names, or is refused. */
@SpringBootTest(classes = [IdentityTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class SignInApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
    ) {
        private val mapper = JsonMapper.builder().build()

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, SqlVendor.of(dataSource))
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

        private fun call(
            method: String,
            path: String,
            body: Any? = null,
            caller: Caller = ADMIN,
        ): Pair<Int, JsonNode?> {
            val spec = client.method(HttpMethod.valueOf(method)).uri(path).headers { it.setBearerAuth(tokens.issue(caller)) }
            val result =
                (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return result.status.value() to result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree)
        }

        private fun invite(email: String): String =
            call("POST", "/api/v1/users", mapOf("email" to email))
                .second!!
                .get("id")
                .stringValue()

        private fun user(id: String): JsonNode = call("GET", "/api/v1/users/$id").second!!

        private fun activations(id: String): Int =
            jdbc.queryForObject(
                "select count(*) from eolent_outbox where type = 'identity.user.activated' and json like ?",
                Int::class.java,
                "%$id%",
            )!!

        @Test
        fun `an invited user signs in with the verified address and is bound to the provider's subject`() {
            val id = invite("ann@alpha.example")
            val subject = "ann-${UUID.randomUUID()}"
            assertEquals(200, access(providerToken(subject, "Ann@Alpha.example", verified = true, name = " Ann ")))
            val ann = user(id)
            assertEquals("active", ann.get("status").stringValue())
            assertEquals("Ann", ann.get("displayName").stringValue())
            assertNotNull(ann.get("lastSeenAt").stringValue())
            assertEquals(1, activations(id))
            // Bound: the address is not needed any more, and the provider's id of the person finds the same user.
            assertEquals(200, access(providerToken(subject)))
            assertEquals(1, activations(id))
        }

        @Test
        fun `an address the provider did not verify binds no invitation`() {
            val id = invite("bea@alpha.example")
            assertEquals(401, access(providerToken("bea-${UUID.randomUUID()}", "bea@alpha.example", verified = false)))
            assertEquals("invited", user(id).get("status").stringValue())
        }

        @Test
        fun `a person with no invitation is refused while auto-provisioning is off`() {
            assertEquals(401, access(providerToken("nobody-${UUID.randomUUID()}", "nobody@alpha.example", verified = true)))
            assertEquals(
                0,
                jdbc.queryForObject("select count(*) from eolent_identity_principal where email = 'nobody@alpha.example'", Int::class.java),
            )
        }

        @Test
        fun `a disabled user is refused at once, and signs in again when enabled`() {
            val id = invite("cid@alpha.example")
            val token = providerToken("cid-${UUID.randomUUID()}", "cid@alpha.example", verified = true)
            assertEquals(200, access(token))
            assertEquals(200, call("POST", "/api/v1/users/$id/actions/disable").first)
            assertEquals(401, access(token), "the instance forgets what it remembered of the user")
            assertEquals(200, call("POST", "/api/v1/users/$id/actions/enable").first)
            assertEquals(200, access(token))
            assertEquals("active", user(id).get("status").stringValue())
        }

        @Test
        fun `a second account with an address that is bound is refused`() {
            invite("dan@alpha.example")
            assertEquals(200, access(providerToken("dan-${UUID.randomUUID()}", "dan@alpha.example", verified = true)))
            assertEquals(401, access(providerToken("other-${UUID.randomUUID()}", "dan@alpha.example", verified = true)))
        }

        @Test
        fun `tokens with no tenant, a broken or unknown tenant, or of an agent are refused`() {
            invite("eve@alpha.example")
            val subject = "eve-${UUID.randomUUID()}"
            assertEquals(401, access(providerToken(subject, "eve@alpha.example", verified = true, tenant = null)), "no tenant")
            assertEquals(401, access(providerToken(subject, "eve@alpha.example", verified = true, tenant = "alpha")), "not a UUID")
            assertEquals(
                401,
                access(providerToken(subject, "eve@alpha.example", verified = true, tenant = UUID.randomUUID().toString())),
                "no such tenant",
            )
            val agent = mapOf("principal_type" to "agent", "on_behalf_of" to ADMIN.id.toString())
            assertEquals(401, access(providerToken(subject, "eve@alpha.example", verified = true, extra = agent)), "an agent")
            // None of them bound the invitation.
            assertEquals(200, access(providerToken(subject, "eve@alpha.example", verified = true)))
        }

        @Test
        fun `the first requests of one person, arriving together, bind one user`() {
            val id = invite("fay@alpha.example")
            val subject = "fay-${UUID.randomUUID()}"
            val token = providerToken(subject, "fay@alpha.example", verified = true)
            val statuses =
                Executors.newFixedThreadPool(PARALLEL).use { pool ->
                    pool.invokeAll((1..PARALLEL).map { Callable { access(token) } }).map { it.get() }
                }
            assertEquals(List(PARALLEL) { 200 }, statuses)
            assertEquals(
                1,
                jdbc.queryForObject("select count(*) from eolent_identity_principal where subject = ?", Int::class.java, subject),
            )
            assertEquals("active", user(id).get("status").stringValue())
            assertEquals(1, activations(id))
        }

        @Test
        fun `tokens whose subject is the principal id pass as they are`() {
            assertEquals(200, access(tokens.issue(ADMIN)))
            assertTrue(call("GET", "/api/v1/users").first == 200)
        }

        companion object {
            private const val PARALLEL = 16

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
