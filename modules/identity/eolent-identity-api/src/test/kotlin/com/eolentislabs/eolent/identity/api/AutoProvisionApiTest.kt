package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.application.PlaceholderAddress
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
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

private fun JsonNode.list(): List<JsonNode> = (0 until size()).map { get(it) }

/**
 * Auto-provisioning: a person with no invitation gets a user with no role. Nothing is remembered between requests here
 * (a cache duration of zero), so each request reads the user afresh.
 */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["eolent.identity.sign-in.auto-provision=true", "eolent.identity.sign-in.principal-cache-duration=0s"],
)
@AutoConfigureRestTestClient
class AutoProvisionApiTest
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
        ): JsonNode? {
            val spec = client.method(HttpMethod.valueOf(method)).uri(path).headers { it.setBearerAuth(tokens.issue(ADMIN)) }
            return (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                .exchange()
                .returnResult(String::class.java)
                .responseBody
                ?.takeIf { it.isNotEmpty() }
                ?.let(mapper::readTree)
        }

        private fun bySubject(subject: String): JsonNode {
            val id =
                jdbc.queryForObject(
                    "select id from eolent_identity_principal where subject = ?",
                    { rs, _ -> SqlVendor.of(dataSource).uuid(rs, "id") },
                    subject,
                )
            return call("GET", "/api/v1/users/$id")!!
        }

        @Test
        fun `a person with a verified address and no invitation gets an active user with no role`() {
            val subject = "gus-${UUID.randomUUID()}"
            assertEquals(200, access(providerToken(subject, "Gus@Alpha.example", verified = true, name = "Gus")))
            val gus = bySubject(subject)
            assertEquals("gus@alpha.example", gus.get("email").stringValue())
            assertEquals("active", gus.get("status").stringValue())
            assertEquals("autoProvisioned", gus.get("source").stringValue())
            assertEquals(0, gus.get("roleIds").size())
            assertEquals(200, access(providerToken(subject)), "the next sign-in finds the same user")
            assertEquals(
                1,
                jdbc.queryForObject("select count(*) from eolent_identity_principal where subject = ?", Int::class.java, subject),
            )
        }

        @Test
        fun `a groups claim of any shape signs in while assignments from groups are off`() {
            val subject = "kim-${UUID.randomUUID()}"
            assertEquals(200, access(providerToken(subject, "kim@alpha.example", verified = true, extra = mapOf("groups" to "staff"))))
        }

        @Test
        fun `a person whose address is not verified gets a placeholder address`() {
            val subject = "hal-${UUID.randomUUID()}"
            assertEquals(200, access(providerToken(subject, "hal@alpha.example", verified = false)))
            assertEquals(PlaceholderAddress.of(PROVIDER, subject), bySubject(subject).get("email").stringValue())
        }

        @Test
        fun `an invitation that waited for the person's address is merged into its user`() {
            val subject = "ida-${UUID.randomUUID()}"
            assertEquals(200, access(providerToken(subject, "ida@alpha.example", verified = false)))
            val roleId = call("POST", "/api/v1/roles", mapOf("name" to "Readers"))!!.get("id").stringValue()
            val invitation =
                call("POST", "/api/v1/users", mapOf("email" to "ida@alpha.example", "roleIds" to listOf(roleId)))!!.get("id").stringValue()
            // The provider has verified the address since.
            assertEquals(200, access(providerToken(subject, "ida@alpha.example", verified = true)))
            val ida = bySubject(subject)
            assertEquals("ida@alpha.example", ida.get("email").stringValue())
            assertEquals("invited", ida.get("source").stringValue())
            assertEquals(listOf(roleId), ida.get("roleIds").list().map { it.stringValue() })
            val retired = call("GET", "/api/v1/users/$invitation")!!
            assertEquals("disabled", retired.get("status").stringValue())
            assertTrue(retired.get("email").stringValue().endsWith("@merged.invalid"))
            assertEquals(0, retired.get("roleIds").size())
        }

        @Test
        fun `the first requests of one person, arriving together, create one user`() {
            val subject = "jo-${UUID.randomUUID()}"
            val token = providerToken(subject, "jo@alpha.example", verified = true)
            val statuses =
                java.util.concurrent.Executors.newFixedThreadPool(PARALLEL).use { pool ->
                    pool.invokeAll((1..PARALLEL).map { java.util.concurrent.Callable { access(token) } }).map { it.get() }
                }
            assertEquals(List(PARALLEL) { 200 }, statuses)
            assertEquals(
                1,
                jdbc.queryForObject("select count(*) from eolent_identity_principal where subject = ?", Int::class.java, subject),
            )
        }

        companion object {
            private const val PARALLEL = 16

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
