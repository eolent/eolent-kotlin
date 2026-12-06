package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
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
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals

/** Host roles from groups (hub spec/permissions.md section 2): only a host operator's token gives them. */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.identity.sign-in.auto-provision=true",
        "eolent.identity.sign-in.group-roles.host-roles[ops]=Auditor",
        "eolent.identity.sign-in.group-roles.tenant-roles[clerks]=Clerk",
        "eolent.identity.sign-in.principal-cache-duration=0s",
    ],
)
@AutoConfigureRestTestClient
class HostGroupRolesApiTest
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
        private val start = Instant.now().epochSecond

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, vendor)
        }

        private fun token(
            subject: String,
            groups: List<String>?,
            issuedAt: Long = start,
            tenant: UUID? = null,
        ): String {
            val claims =
                JWTClaimsSet
                    .Builder()
                    .issuer(PROVIDER)
                    .subject(subject)
                    .issueTime(Date.from(Instant.ofEpochSecond(issuedAt)))
                    .expirationTime(Date.from(Instant.ofEpochSecond(issuedAt + 60)))
                    .claim("email", "$subject@alpha.example")
                    .claim("email_verified", true)
                    .apply {
                        tenant?.let { claim("tenant_id", it.toString()) }
                        groups?.let { claim("groups", it) }
                    }.build()
            return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims)
                .apply { sign(MACSigner("a test key of at least thirty-two bytes for HS256".toByteArray())) }
                .serialize()
        }

        // Any operation that needs a caller signs the token in; its own answer does not matter here.
        private fun signIn(token: String) {
            client
                .get()
                .uri("/api/v1/host/operators")
                .headers { it.setBearerAuth(token) }
                .exchange()
                .returnResult(String::class.java)
        }

        private fun call(
            method: String,
            path: String,
            body: Any? = null,
        ): JsonNode? {
            val spec = client.method(HttpMethod.valueOf(method)).uri(path).headers { it.setBearerAuth(tokens.issue(HOST_ADMIN)) }
            val result =
                (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree)
        }

        private fun operator(subject: String): String =
            call("POST", "/api/v1/host/operators", mapOf("issuer" to PROVIDER, "subject" to subject))!!.get("id").stringValue()

        private fun hostRoles(operatorId: String): List<String> =
            jdbc.query(
                "select role_id from eolent_identity_host_role_assignment where operator_id = ?",
                { rs: java.sql.ResultSet, _: Int -> vendor.uuid(rs, "role_id").toString() },
                vendor.uuid(UUID.fromString(operatorId)),
            )

        private fun person(): String = "op-${UUID.randomUUID()}"

        @Test
        fun `a mapped group gives an operator the host role, and a later token without it takes it`() {
            val auditor = call("POST", "/api/v1/host/roles", mapOf("name" to "Auditor"))!!.get("id").stringValue()
            val subject = person()
            val id = operator(subject)
            signIn(token(subject, listOf("ops")))
            assertEquals(listOf(auditor), hostRoles(id))
            signIn(token(subject, listOf("ops"), issuedAt = start - 1))
            signIn(token(subject, emptyList(), issuedAt = start + 1))
            assertEquals(emptyList(), hostRoles(id))
            signIn(token(subject, listOf("ops"), issuedAt = start + 1))
            assertEquals(emptyList(), hostRoles(id), "a token issued no later than the last one changes nothing")
        }

        @Test
        fun `a host role given by hand stays when the group goes`() {
            val auditor = call("POST", "/api/v1/host/roles", mapOf("name" to "Auditor"))!!.get("id").stringValue()
            val subject = person()
            val id = operator(subject)
            signIn(token(subject, listOf("ops")))
            call("PUT", "/api/v1/host/operators/$id/roles/$auditor")
            signIn(token(subject, emptyList(), issuedAt = start + 1))
            assertEquals(listOf(auditor), hostRoles(id))
        }

        @Test
        fun `a host role created after the first sign-in is given with the next newer token`() {
            val subject = person()
            val id = operator(subject)
            signIn(token(subject, listOf("ops")))
            assertEquals(emptyList(), hostRoles(id))
            val auditor = call("POST", "/api/v1/host/roles", mapOf("name" to "Auditor"))!!.get("id").stringValue()
            signIn(token(subject, listOf("ops"), issuedAt = start + 1))
            assertEquals(listOf(auditor), hostRoles(id))
        }

        @Test
        fun `a host role taken by hand stays taken until the groups change`() {
            val auditor = call("POST", "/api/v1/host/roles", mapOf("name" to "Auditor"))!!.get("id").stringValue()
            val subject = person()
            val id = operator(subject)
            signIn(token(subject, listOf("ops")))
            call("DELETE", "/api/v1/host/operators/$id/roles/$auditor")
            signIn(token(subject, listOf("ops"), issuedAt = start + 1))
            assertEquals(emptyList(), hostRoles(id))
            signIn(token(subject, emptyList(), issuedAt = start + 2))
            signIn(token(subject, listOf("ops"), issuedAt = start + 3))
            assertEquals(listOf(auditor), hostRoles(id))
        }

        @Test
        fun `a tenant user's token never gives a host role`() {
            call("POST", "/api/v1/host/roles", mapOf("name" to "Auditor"))
            val subject = person()
            signIn(token(subject, listOf("ops", "clerks"), tenant = TENANT))
            assertEquals(
                0,
                jdbc.queryForObject(
                    "select count(*) from eolent_identity_host_role_assignment where from_groups = ?",
                    Int::class.java,
                    true,
                ),
            )
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
