package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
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
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The deployment went back to [OLD] and names [NEW] as the former issuer (plan section 8), with auto-provisioning on: who
 * moved moves back by the same rule, who did not move signs in as before, and a new person is provisioned as before.
 */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.identity.sign-in.former-issuer.issuer=$NEW",
        "eolent.identity.sign-in.former-issuer.administrators[0]=boss@alpha.example",
        "eolent.identity.sign-in.auto-provision=true",
        "eolent.identity.sign-in.principal-cache-duration=0s",
    ],
)
@AutoConfigureRestTestClient
class GoingBackApiTest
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
            val result =
                (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree)
        }

        private fun bound(
            email: String,
            issuer: String,
            subject: String,
        ): String {
            val id = call("POST", "/api/v1/users", mapOf("email" to email))!!.get("id").stringValue()
            assertEquals(200, access(providerToken(subject, email, verified = true, issuer = issuer)))
            return id
        }

        private fun issuerOf(id: String): String? =
            jdbc.queryForObject(
                "select issuer from eolent_identity_principal where id = ?",
                String::class.java,
                vendor.uuid(UUID.fromString(id)),
            )

        @Test
        fun `a moved and an unmoved user both sign in, the moved one moves back, a new person is provisioned`() {
            val moved = bound("amy@alpha.example", NEW, "amy-new")
            val unmoved = bound("ben@alpha.example", OLD, "ben-old")
            // The unmoved one signs in as before, the moved one by the rule.
            assertEquals(200, access(providerToken("ben-old", issuer = OLD)))
            assertEquals(200, access(providerToken("amy-old", "amy@alpha.example", verified = true, issuer = OLD)))
            assertEquals(OLD, issuerOf(moved))
            assertEquals(OLD, issuerOf(unmoved))
            // Auto-provisioning works as before while the rule is on.
            assertEquals(200, access(providerToken("new-${UUID.randomUUID()}", "newbie@alpha.example", verified = true, issuer = OLD)))
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("eolent.identity.sign-in.former-issuer.until") { Instant.now().plus(Duration.ofDays(30)).toString() }
            }
        }
    }
