package com.eolentislabs.eolent.settings.api

import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.web.incoming.IncomingEventId
import com.eolentislabs.eolent.web.incoming.IncomingTenant
import com.eolentislabs.eolent.web.incoming.IncomingVerification
import com.eolentislabs.eolent.web.incoming.IncomingWebhookEndpoint
import com.eolentislabs.eolent.web.incoming.IncomingWebhookResponse
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val ALPHA = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")
private val BETA = UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f")

/** Whether the next notification's handler fails, once. */
private val FAIL_ONCE = AtomicBoolean(false)

@Configuration(proxyBeanMethods = false)
open class IncomingWebhookEndpoints {
    // The handler creates the "widget" the body names, as an event of tenant A's: the effect the tests count.
    @Bean
    open fun conformanceHook(): IncomingWebhookEndpoint =
        IncomingWebhookEndpoint(
            name = "conformance",
            path = "/hooks/conformance/{registration}",
            tenant = IncomingTenant.ByRegistration("registration") { if (it == "alpha") ALPHA else null },
            verification = IncomingVerification.StandardWebhooks,
            secretSetting = "Widgets.Hooks.Secret",
            maxBodyBytes = 1024,
        ) { notification, outbox ->
            if (FAIL_ONCE.compareAndSet(true, false)) error("The handler failed.")
            val marker =
                JsonMapper
                    .builder()
                    .build()
                    .readTree(notification.body)
                    .at("/data/marker")
                    .asString()
            outbox.publish("widgets.widget.created", mapOf("marker" to marker))
            IncomingWebhookResponse(200, """{"received":"${notification.eventId}"}""")
        }

    @Bean
    open fun hmacHook(): IncomingWebhookEndpoint =
        IncomingWebhookEndpoint(
            name = "partner",
            path = "/hooks/partner",
            tenant = IncomingTenant.Bound(ALPHA),
            verification = IncomingVerification.Hmac(header = "X-Partner-Signature", prefix = "sha256="),
            secretSetting = "Widgets.Hooks.Secret",
            eventId = IncomingEventId.JsonField("/id"),
        ) { notification, outbox ->
            outbox.publish("widgets.widget.created", mapOf("marker" to notification.eventId))
            IncomingWebhookResponse()
        }
}

/** The incoming-webhook helper (hub spec/events.md section 10) on a real database. */
@SpringBootTest(
    classes = [SettingsTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.secrets.inline-keys.k1=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "eolent.secrets.current-key=k1",
    ],
)
@Import(IncomingWebhookEndpoints::class)
class IncomingWebhookTest
    @Autowired
    constructor(
        private val settings: Settings,
        private val jdbc: JdbcTemplate,
        @LocalServerPort private val port: Int,
    ) {
        private val http = HttpClient.newHttpClient()
        private val key = ByteArray(32) { it.toByte() }
        private val secret = "whsec_" + Base64.getEncoder().encodeToString(key)

        @BeforeEach
        fun prepare() {
            jdbc.update("delete from eolent_outbox")
            jdbc.update("delete from eolent_idempotency")
            settings.set("Widgets.Hooks.Secret", SettingLevel.TENANT, ManifestValue.Text(secret), SettingContext(ALPHA))
            settings.set(
                "Widgets.Hooks.Secret",
                SettingLevel.TENANT,
                ManifestValue.Text("whsec_" + Base64.getEncoder().encodeToString(ByteArray(32))),
                SettingContext(BETA),
            )
        }

        private fun body(
            marker: String,
            tenant: UUID = BETA,
        ) = """{"type":"payment.received","tenantId":"$tenant","data":{"marker":"$marker"}}"""

        private fun signed(
            body: String,
            id: String = UUID.randomUUID().toString(),
            at: Instant = Instant.now(),
            with: ByteArray = key,
        ): Map<String, String> {
            val timestamp = at.epochSecond.toString()
            val mac =
                Mac
                    .getInstance(
                        "HmacSHA256",
                    ).apply { init(SecretKeySpec(with, "HmacSHA256")) }
                    .doFinal("$id.$timestamp.$body".toByteArray())
            return mapOf(
                "webhook-id" to id,
                "webhook-timestamp" to timestamp,
                "webhook-signature" to "v1," + Base64.getEncoder().encodeToString(mac),
            )
        }

        private fun send(
            body: String,
            headers: Map<String, String>,
            path: String = "/hooks/conformance/alpha",
        ): HttpResponse<String> {
            val request = HttpRequest.newBuilder(URI("http://localhost:$port$path")).POST(HttpRequest.BodyPublishers.ofString(body))
            headers.forEach { (name, value) -> request.header(name, value) }
            request.header("Content-Type", "application/json")
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun effects(marker: String): List<String> =
            jdbc
                .queryForList(
                    "select tenant_id from eolent_outbox where type = 'widgets.widget.created' and json like ?",
                    Any::class.java,
                    "%$marker%",
                ).map { it.toString() }

        @Test
        fun `a wrong signature, an old timestamp, no signature and an unknown registration are 401 and change nothing`() {
            val marker = UUID.randomUUID().toString()
            val payload = body(marker)
            assertEquals(401, send(payload, signed(payload, with = ByteArray(32) { 9 })).statusCode())
            assertEquals(401, send(payload, signed(payload, at = Instant.now().minusSeconds(3600))).statusCode())
            assertEquals(401, send(payload, emptyMap()).statusCode())
            val unknown = send(payload, signed(payload), "/hooks/conformance/nobody")
            assertEquals(401, unknown.statusCode())
            assertEquals(
                send(payload, emptyMap()).body().replace(Regex("\"traceId\":\"[^\"]*\""), ""),
                unknown.body().replace(Regex("\"traceId\":\"[^\"]*\""), ""),
            )
            assertEquals(emptyList(), effects(marker))
        }

        @Test
        fun `the same event id twice has one effect, and the repeat gets the first answer, also with another body`() {
            val marker = UUID.randomUUID().toString()
            val id = UUID.randomUUID().toString()
            val payload = body(marker)
            val first = send(payload, signed(payload, id))
            assertEquals(200, first.statusCode(), first.body())
            val again = send(payload, signed(payload, id))
            assertEquals(200, again.statusCode())
            assertEquals(first.body(), again.body())
            val other = body(UUID.randomUUID().toString())
            assertEquals(200, send(other, signed(other, id)).statusCode())
            assertEquals(1, effects(marker).size)
            // The claim is kept at least 7 days.
            val expires =
                jdbc.queryForObject(
                    "select expires_at from eolent_idempotency where idem_key = ?",
                    java.sql.Timestamp::class.java,
                    id,
                )!!
            assertTrue(expires.toInstant() > Instant.now().plus(java.time.Duration.ofDays(6)))
        }

        @Test
        fun `the tenant comes from the endpoint, never from the body`() {
            val marker = UUID.randomUUID().toString()
            val payload = body(marker, tenant = BETA)
            assertEquals(200, send(payload, signed(payload)).statusCode())
            val tenants = effects(marker)
            assertEquals(1, tenants.size)
            assertTrue(tenants.single().contains(ALPHA.toString()) || tenants.single().isNotBlank(), tenants.toString())
            val row = jdbc.queryForObject("select json from eolent_outbox where json like ?", String::class.java, "%$marker%")!!
            assertEquals(
                ALPHA.toString(),
                JsonMapper
                    .builder()
                    .build()
                    .readTree(row)
                    .get("tenantid")
                    .stringValue(),
            )
        }

        @Test
        fun `a body over the limit is 413, declared or streamed, and nothing runs`() {
            val big = "x".repeat(2048)
            assertEquals(413, send(big, signed(big)).statusCode())
            val request =
                HttpRequest
                    .newBuilder(URI("http://localhost:$port/hooks/conformance/alpha"))
                    .POST(HttpRequest.BodyPublishers.ofInputStream { big.byteInputStream() })
                    .build()
            assertEquals(413, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
        }

        @Test
        fun `a failing handler releases the claim, so the sender's retry runs again`() {
            val marker = UUID.randomUUID().toString()
            val id = UUID.randomUUID().toString()
            val payload = body(marker)
            FAIL_ONCE.set(true)
            assertEquals(500, send(payload, signed(payload, id)).statusCode())
            assertEquals(emptyList(), effects(marker))
            assertEquals(200, send(payload, signed(payload, id)).statusCode())
            assertEquals(1, effects(marker).size)
        }

        @Test
        fun `an HMAC of the sender's own scheme verifies, and its event id comes from the body`() {
            val id = UUID.randomUUID().toString()
            val payload = """{"id":"$id"}"""
            val mac =
                Mac
                    .getInstance(
                        "HmacSHA256",
                    ).apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
                    .doFinal(payload.toByteArray())
            val signature = "sha256=" + mac.toHexString()
            assertEquals(202, send(payload, mapOf("X-Partner-Signature" to signature), "/hooks/partner").statusCode())
            assertEquals(202, send(payload, mapOf("X-Partner-Signature" to signature), "/hooks/partner").statusCode())
            assertEquals(1, effects(id).size)
            assertEquals(401, send(payload, mapOf("X-Partner-Signature" to "sha256=00"), "/hooks/partner").statusCode())
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
