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
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals

/** The principal cache is on (its default): a move and a reset forget the old pair at once on this instance. */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["eolent.identity.sign-in.former-issuer.issuer=$OLD"],
)
@AutoConfigureRestTestClient
class FormerIssuerCacheApiTest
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
            val result =
                (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree)
        }

        private fun invite(email: String): String = call("POST", "/api/v1/users", mapOf("email" to email))!!.get("id").stringValue()

        @Test
        fun `after a move the old pair is refused at once, though the instance remembered it`() {
            invite("una@alpha.example")
            val old = providerToken("una-old", "una@alpha.example", verified = true, issuer = OLD)
            assertEquals(200, access(old))
            assertEquals(200, access(old), "remembered")
            assertEquals(200, access(providerToken("una-new", "una@alpha.example", verified = true, issuer = NEW)))
            assertEquals(401, access(old), "the cache entry of the old pair went with the move")
            assertEquals(200, access(providerToken("una-new", issuer = NEW)))
        }

        @Test
        fun `after a reset the old pair is refused at once, though the instance remembered it`() {
            val id = invite("val@alpha.example")
            val old = providerToken("val-old", issuer = OLD)
            assertEquals(200, access(providerToken("val-old", "val@alpha.example", verified = true, issuer = OLD)))
            assertEquals(200, access(old), "remembered")
            call("POST", "/api/v1/users/$id/actions/reset-sign-in")
            assertEquals(401, access(old))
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
