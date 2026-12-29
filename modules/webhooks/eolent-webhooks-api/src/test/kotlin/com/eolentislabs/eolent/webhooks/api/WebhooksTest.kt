package com.eolentislabs.eolent.webhooks.api

import com.eolentislabs.eolent.data.SecretColumnRows
import com.eolentislabs.eolent.data.SecretProtectorHolder
import com.eolentislabs.eolent.http.EolentHttpClients
import com.eolentislabs.eolent.http.ExemptAddress
import com.eolentislabs.eolent.http.OutgoingAddressPolicy
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.secrets.RecordSecrets
import com.eolentislabs.eolent.kernel.secrets.SecretPurposes
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import com.eolentislabs.eolent.webhooks.application.Delivery
import com.eolentislabs.eolent.webhooks.application.DeliveryStatus
import com.eolentislabs.eolent.webhooks.application.WebhookOptions
import com.eolentislabs.eolent.webhooks.application.WebhookSecrets
import com.eolentislabs.eolent.webhooks.infrastructure.JdbcWebhookStore
import com.eolentislabs.eolent.webhooks.infrastructure.WebhookDispatcher
import com.standardwebhooks.Webhook
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.http.HttpMethod
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val TENANT_A = TenantInfo(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), "alpha", TenantStatus.ACTIVE, "Alpha")
private val TENANT_B = TenantInfo(UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f"), "beta", TenantStatus.ACTIVE, "Beta")
private val USER_A = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000a"), TENANT_A.id)
private val USER_B = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000b"), TENANT_B.id)
private val OPERATOR = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-00000000000c"), null)

private fun JsonNode.elements(): List<JsonNode> = (0 until size()).map { get(it) }

/**
 * A receiver on loopback: it records every request, and answers 204 or, for paths under /down, 500. A path under /hold is
 * answered only after [Receiver.held] is counted down.
 */
object Receiver {
    class Received(
        val path: String,
        val headers: Map<String, List<String>>,
        val body: String,
    )

    val requests = ConcurrentLinkedQueue<Received>()

    /** Requests to paths under /hold wait for this before they are answered. */
    val held = CountDownLatch(1)
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = Executors.newVirtualThreadPerTaskExecutor()
            createContext("/") { exchange ->
                val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
                requests += Received(exchange.requestURI.path, exchange.requestHeaders.mapKeys { it.key.lowercase() }, body)
                if (exchange.requestURI.path.startsWith("/hold")) held.await(30, TimeUnit.SECONDS)
                exchange.sendResponseHeaders(if (exchange.requestURI.path.startsWith("/down")) 500 else 204, -1)
                exchange.close()
            }
            start()
        }
    val port: Int = server.address.port
    val base: String = "http://127.0.0.1:$port"

    fun at(path: String): List<Received> = requests.filter { it.path == path }
}

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class WebhooksTestApplication {
    @Bean
    open fun tenants(): TenantDirectory =
        object : TenantDirectory {
            override fun findById(id: UUID) = listOf(TENANT_A, TENANT_B).firstOrNull { it.id == id }

            override fun findBySlug(slug: String) = listOf(TENANT_A, TENANT_B).firstOrNull { it.slug == slug }
        }

    @Bean
    open fun grants(): RoleGrants =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ): Set<PermissionName> =
                if (principalId == USER_A.id ||
                    principalId == USER_B.id
                ) {
                    setOf(PermissionName("Webhooks.Subscriptions.Manage"))
                } else {
                    emptySet()
                }

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun hostGrants(principalId: UUID): Set<PermissionName> =
                if (principalId == OPERATOR.id) setOf(PermissionName("Webhooks.HostSubscriptions.Manage")) else emptySet()

            override fun isHostAdministrator(principalId: UUID) = false
        }
}

object TestDatabase {
    private val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"

    private val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> = if (image.startsWith("mysql:")) MySQLContainer(image) else PostgreSQLContainer(image)
        db.also { it.start() }
    }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { container.jdbcUrl }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
        registry.add("spring.jpa.open-in-view") { "false" }
        registry.add("eolent.outgoing-addresses.exempt") { "127.0.0.1:${Receiver.port}" }
        registry.add("eolent.outgoing-addresses.require-https") { "false" }
    }
}

/** The webhooks module (hub spec/events.md section 9) on a real database; a receiver verifies with a Standard Webhooks library. */
@SpringBootTest(
    classes = [WebhooksTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.secrets.inline-keys.k1=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "eolent.secrets.current-key=k1",
        "eolent.webhooks.poll-interval=PT0.05S",
        "eolent.data.outbox.poll-interval=PT0.05S",
    ],
)
@AutoConfigureRestTestClient
class WebhooksTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val unitOfWork: UnitOfWork,
        private val store: JdbcWebhookStore,
        private val secrets: SecretProtectorHolder,
        private val records: RecordSecrets,
        private val rows: SecretColumnRows,
    ) {
        private val mapper = JsonMapper.builder().build()

        private class Answer(
            val status: Int,
            val text: String,
            val body: JsonNode?,
        )

        @BeforeEach
        fun clear() {
            jdbc.update("delete from eolent_webhook_delivery")
            jdbc.update("delete from eolent_webhook_subscription")
            Receiver.requests.clear()
        }

        private fun call(
            method: String,
            path: String,
            caller: Caller = USER_A,
            body: Any? = null,
        ): Answer {
            val spec =
                client
                    .method(HttpMethod.valueOf(method))
                    .uri(path)
                    .headers { it.setBearerAuth(tokens.issue(caller)) }
            val result = (if (body != null) spec.body(body) else spec).exchange().returnResult(String::class.java)
            val text = result.responseBody.orEmpty()
            return Answer(result.status.value(), text, text.takeIf { it.isNotEmpty() }?.let(mapper::readTree))
        }

        private fun subscribe(
            path: String,
            caller: Caller = USER_A,
            host: Boolean = false,
            types: List<String> = listOf("widgets.*"),
        ): Answer =
            call(
                "POST",
                "/api/v1/${if (host) "host-" else ""}webhook-subscriptions",
                caller,
                mapOf(
                    "url" to Receiver.base + path,
                    "eventTypes" to types,
                ),
            )

        // Publishes an event in [tenant] (none: an event without tenantid) and returns its id.
        private fun publish(tenant: UUID?): UUID {
            val type = if (tenant == null) "widgets.gadget.created" else "widgets.widget.created"
            val publish = { unitOfWork.run { outbox -> outbox.publish(type, mapOf("name" to "w"), UUID.randomUUID().toString()).id } }
            return if (tenant != null) TenantContext.inTenant(tenant, publish) else publish()
        }

        private fun awaitUntil(
            seconds: Long = 10,
            condition: () -> Boolean,
        ) {
            val until = System.nanoTime() + seconds * 1_000_000_000L
            while (!condition()) {
                check(System.nanoTime() < until) { "The condition did not become true within $seconds seconds." }
                Thread.sleep(20)
            }
        }

        private fun verify(
            secret: String,
            received: Receiver.Received,
        ) = Webhook(secret).verify(received.body, received.headers)

        @Test
        fun `a secret stored before per-row purposes still signs, and re-encryption moves it to its row`() {
            val created = subscribe("/legacy")
            val secret = created.body!!.get("secret").stringValue()
            val id = UUID.fromString(created.body.get("id").stringValue())
            val legacy = secrets.protector!!.protect(SecretPurposes.WEBHOOK_SUBSCRIPTION, secret)
            jdbc.update("update eolent_webhook_subscription set secret_protected = ?", legacy)
            publish(TENANT_A.id)
            awaitUntil { Receiver.at("/legacy").isNotEmpty() }
            verify(secret, Receiver.at("/legacy").single())
            assertEquals(1, rows.countLegacy(WebhookSecrets.CURRENT).legacy)
            val before = store.subscriptionById(id)!!

            assertEquals(1, rows.reencrypt(WebhookSecrets.CURRENT, null).rewritten)

            val after = store.subscriptionById(id)!!
            assertEquals(before.version, after.version, "the value did not change, so the version does not")
            assertEquals(secret, records.reveal(WebhookSecrets.CURRENT, id, after.secretProtected))
            assertEquals(0, rows.countLegacy(WebhookSecrets.CURRENT).legacy)
            // A change read before the rewrite does not put the old text back.
            assertTrue(store.update(before.copy(active = false, version = before.version + 1), before.version))
            assertEquals(after.secretProtected, store.subscriptionById(id)!!.secretProtected)
        }

        @Test
        fun `an unreadable current secret fails the delivery, although the previous one is still valid`() {
            val id = subscribe("/unreadable").body!!.get("id").stringValue()
            assertEquals(200, call("POST", "/api/v1/webhook-subscriptions/$id/actions/rotate-secret").status)
            jdbc.update("update eolent_webhook_subscription set secret_protected = ?", "v1:k1:AAAA")
            publish(TENANT_A.id)
            awaitUntil { (jdbc.queryForObject("select max(attempts) from eolent_webhook_delivery", Int::class.java) ?: 0) >= 1 }
            assertTrue(Receiver.at("/unreadable").isEmpty(), "nothing is sent with the previous secret alone")
        }

        @Test
        fun `a subscription receives its tenant's events, signed with the secret shown once`() {
            val created = subscribe("/a")
            assertEquals(201, created.status, created.text)
            val secret = created.body!!.get("secret").stringValue()
            assertTrue(secret.matches(Regex("^whsec_[A-Za-z0-9+/=]+$")))
            val id = created.body.get("id").stringValue()
            val read = call("GET", "/api/v1/webhook-subscriptions/$id")
            assertFalse(read.body!!.has("secret") || secret in read.text)
            assertNotNull(read.body.get("secretSetAt").stringValue())
            assertFalse(secret in call("GET", "/api/v1/webhook-subscriptions").text)
            val event = publish(TENANT_A.id)
            awaitUntil { Receiver.at("/a").isNotEmpty() }
            val delivery = Receiver.at("/a").single()
            assertTrue(delivery.headers["content-type"]!!.single().startsWith("application/cloudevents+json"))
            assertEquals(event.toString(), delivery.headers["webhook-id"]!!.single())
            assertEquals(TENANT_A.id.toString(), mapper.readTree(delivery.body).get("tenantid").stringValue())
            verify(secret, delivery)
            // The stored secret is protected, never plain.
            val stored = jdbc.queryForObject("select secret_protected from eolent_webhook_subscription", String::class.java)!!
            assertFalse(secret in stored)
        }

        @Test
        fun `another tenant's subscription and a host subscription never receive a tenant's event`() {
            assertEquals(201, subscribe("/mine").status)
            assertEquals(201, subscribe("/other", USER_B).status)
            assertEquals(201, subscribe("/host", OPERATOR, host = true).status)
            val event = publish(TENANT_A.id)
            awaitUntil { Receiver.at("/mine").isNotEmpty() }
            Thread.sleep(300)
            assertEquals(emptyList(), Receiver.at("/other").map { it.headers["webhook-id"] })
            assertEquals(emptyList(), Receiver.at("/host").map { it.headers["webhook-id"] })
            // An event without a tenant reaches the host subscription only.
            val host = publish(null)
            awaitUntil { Receiver.at("/host").isNotEmpty() }
            assertEquals(
                host.toString(),
                Receiver
                    .at("/host")
                    .single()
                    .headers["webhook-id"]!!
                    .single(),
            )
            assertEquals(listOf(event.toString()), Receiver.at("/mine").map { it.headers["webhook-id"]!!.single() })
            // A tenant principal never sees a host subscription.
            assertFalse(call("GET", "/api/v1/webhook-subscriptions").text.contains("/host"))
            assertEquals(403, call("GET", "/api/v1/host-webhook-subscriptions").status)
        }

        @Test
        fun `a resent delivery carries the same webhook-id, and after a rotation both secrets verify`() {
            val created = subscribe("/r")
            val secret = created.body!!.get("secret").stringValue()
            val subscription = created.body.get("id").stringValue()
            publish(TENANT_A.id)
            awaitUntil { Receiver.at("/r").isNotEmpty() }
            val deliveries = call("GET", "/api/v1/webhook-deliveries?filter[subscriptionId]=$subscription")
            assertEquals(200, deliveries.status, deliveries.text)
            val delivery =
                deliveries.body!!
                    .get("items")
                    .elements()
                    .single()
            awaitUntil {
                call("GET", "/api/v1/webhook-deliveries")
                    .body!!
                    .get("items")
                    .elements()
                    .single()
                    .get("status")
                    .stringValue() ==
                    "succeeded"
            }
            val rotated = call("POST", "/api/v1/webhook-subscriptions/$subscription/actions/rotate-secret")
            assertEquals(200, rotated.status, rotated.text)
            val newSecret = rotated.body!!.get("secret").stringValue()
            assertEquals(202, call("POST", "/api/v1/webhook-deliveries/${delivery.get("id").stringValue()}/actions/resend").status)
            awaitUntil { Receiver.at("/r").size == 2 }
            val (first, second) = Receiver.at("/r")
            assertEquals(first.headers["webhook-id"], second.headers["webhook-id"])
            assertEquals(
                2,
                second.headers["webhook-signature"]!!
                    .single()
                    .split(' ')
                    .size,
            )
            verify(newSecret, second)
            verify(secret, second)
            assertEquals(404, call("POST", "/api/v1/webhook-subscriptions/$subscription/actions/unknown").status)
        }

        @Test
        fun `a delivery resent while the receiver has it is sent once more`() {
            val subscription = subscribe("/hold/r").body!!.get("id").stringValue()
            publish(TENANT_A.id)
            try {
                awaitUntil(60) { Receiver.at("/hold/r").size == 1 }
                val delivery = call("GET", "/api/v1/webhook-deliveries?filter[subscriptionId]=$subscription").body!!.get("items")
                val id =
                    delivery
                        .elements()
                        .single()
                        .get("id")
                        .stringValue()
                // Twice during the same attempt: one more delivery, not two.
                repeat(2) {
                    val resent = call("POST", "/api/v1/webhook-deliveries/$id/actions/resend")
                    assertEquals(202, resent.status, resent.text)
                    assertEquals("delivering", resent.body!!.get("status").stringValue())
                }
                assertEquals(1, Receiver.at("/hold/r").size, "no second attempt while the first is in flight")
            } finally {
                Receiver.held.countDown()
            }
            awaitUntil(60) {
                jdbc.queryForObject("select status from eolent_webhook_delivery", String::class.java) == "succeeded" &&
                    Receiver.at("/hold/r").size == 2
            }
            Thread.sleep(300)
            val (first, second) = Receiver.at("/hold/r")
            assertEquals(first.headers["webhook-id"], second.headers["webhook-id"])
        }

        @Test
        fun `a resend during an attempt that succeeds queues the delivery again`() = resendDuringAttempt(true, 204, null)

        @Test
        fun `a resend during an attempt that fails and would be retried queues the delivery for now`() =
            resendDuringAttempt(false, 500, Duration.ofHours(1))

        @Test
        fun `a resend during the last failed attempt queues the delivery again`() = resendDuringAttempt(false, 500, null)

        // At the level of the store, a day ahead: the application's own dispatcher, at the real time, leaves the delivery alone.
        private fun resendDuringAttempt(
            delivered: Boolean,
            status: Int,
            retryAfter: Duration?,
        ) {
            val (delivery, start) = failedOnce()
            val second = start.plusSeconds(60)
            assertTrue(store.take(delivery.copy(attempts = 1), second))
            val resentAt = second.plusSeconds(1)
            assertEquals(DeliveryStatus.DELIVERING, store.resend(delivery.id, TENANT_A.id, resentAt)!!.status)
            val taken = delivery.copy(status = DeliveryStatus.DELIVERING, attempts = 1)
            val end = second.plusSeconds(2)
            assertTrue(
                store.finish(taken, second, delivered, status, "answered $status", retryAfter?.let { end + it }, end),
                "the end of the attempt is still its own",
            )

            val queued = store.delivery(delivery.id, TENANT_A.id)!!
            assertEquals(DeliveryStatus.PENDING, queued.status)
            assertEquals(0, queued.attempts)
            assertEquals(null, queued.firstAttemptAt)
            assertEquals(resentAt, queued.nextAttemptAt)
            assertEquals(status, queued.lastStatus)
            assertEquals("answered $status", queued.lastError)
            assertMarkCleared()
            // The next attempt ends as any other: the wish was used up.
            assertTrue(store.take(queued, end))
            assertTrue(store.finish(queued, end, true, 204, null, null, end))
            assertEquals(DeliveryStatus.SUCCEEDED, store.delivery(delivery.id, TENANT_A.id)!!.status)
        }

        @Test
        fun `a resend during an attempt survives its stale release`() {
            val (delivery, start) = failedOnce()
            val second = start.plusSeconds(60)
            assertTrue(store.take(delivery.copy(attempts = 1), second))
            val resentAt = second.plusSeconds(1)
            store.resend(delivery.id, TENANT_A.id, resentAt)
            assertEquals(1, store.release(second.plusSeconds(1)))

            val queued = store.delivery(delivery.id, TENANT_A.id)!!
            assertEquals(DeliveryStatus.PENDING, queued.status)
            assertEquals(0, queued.attempts)
            assertEquals(null, queued.firstAttemptAt)
            assertEquals(resentAt, queued.nextAttemptAt)
            assertMarkCleared()
        }

        @Test
        fun `a resend of an ended delivery starts over`() {
            val (delivery, start) = failedOnce()
            val second = start.plusSeconds(60)
            assertTrue(store.take(delivery.copy(attempts = 1), second))
            assertTrue(store.finish(delivery.copy(attempts = 1), second, false, 500, "answered 500", null, second))
            val resentAt = second.plusSeconds(1)

            val queued = store.resend(delivery.id, TENANT_A.id, resentAt)!!

            assertEquals(DeliveryStatus.PENDING, queued.status)
            assertEquals(0, queued.attempts)
            assertEquals(null, queued.firstAttemptAt)
            assertEquals(resentAt, queued.nextAttemptAt)
        }

        // A delivery whose first attempt failed and waits for its retry, and the start of that attempt.
        private fun failedOnce(): Pair<Delivery, Instant> {
            val subscription = UUID.fromString(subscribe("/resend-store").body!!.get("id").stringValue())
            val start = Instant.now().plusSeconds(86_400).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            val delivery = pending(subscription, start).also(store::insertDelivery)
            assertTrue(store.take(delivery, start))
            assertTrue(store.finish(delivery, start, false, 500, "answered 500", start.plusSeconds(60), start))
            return delivery to start
        }

        private fun assertMarkCleared() =
            assertEquals(
                0,
                jdbc.queryForObject(
                    "select count(*) from eolent_webhook_subscription where in_flight_delivery_id is not null",
                    Int::class.java,
                ),
            )

        @Test
        fun `an internal address is refused, and a change of the subscription needs its version`() {
            for (url in listOf("http://10.0.0.1/hook", "http://127.0.0.1:1/hook", "http://169.254.169.254/latest", "http://[::1]/hook")) {
                val refused = call("POST", "/api/v1/webhook-subscriptions", body = mapOf("url" to url, "eventTypes" to listOf("widgets.*")))
                assertEquals(400, refused.status, url)
                assertEquals("Eolent.Validation", refused.body!!.get("code").stringValue())
            }
            assertEquals(
                400,
                call(
                    "POST",
                    "/api/v1/webhook-subscriptions",
                    body =
                        mapOf(
                            "url" to Receiver.base + "/x",
                            "eventTypes" to listOf("Not A Type"),
                        ),
                ).status,
            )
            val id = subscribe("/v").body!!.get("id").stringValue()
            val patch =
                client
                    .patch()
                    .uri("/api/v1/webhook-subscriptions/$id")
                    .headers {
                        it.setBearerAuth(tokens.issue(USER_A))
                        it.set("If-Match", "\"1\"")
                    }.body(mapOf("active" to false))
                    .exchange()
                    .returnResult(String::class.java)
            assertEquals(200, patch.status.value(), patch.responseBody)
            assertFalse(mapper.readTree(patch.responseBody).get("active").booleanValue())
            assertEquals(428, call("PATCH", "/api/v1/webhook-subscriptions/$id", body = mapOf("active" to true)).status)
            assertEquals(204, call("DELETE", "/api/v1/webhook-subscriptions/$id").status)
            assertEquals(404, call("GET", "/api/v1/webhook-subscriptions/$id").status)
        }

        @Test
        fun `a value that cannot be read is a validation error at its place in the body`() {
            val url = Receiver.base + "/n"
            val types = listOf("widgets.*", null)
            val id = subscribe("/n").body!!.get("id").stringValue()
            val cases =
                listOf(
                    call("POST", "/api/v1/webhook-subscriptions", body = mapOf("url" to url, "eventTypes" to types)) to "/eventTypes/1",
                    call("PATCH", "/api/v1/webhook-subscriptions/$id", body = mapOf("eventTypes" to types)) to "/eventTypes/1",
                    call("POST", "/api/v1/webhook-subscriptions", body = mapOf("url" to emptyMap<String, Any>())) to "/url",
                )
            for ((answer, pointer) in cases) {
                assertEquals(400, answer.status, answer.text)
                val item =
                    answer.body!!
                        .get("errors")
                        .elements()
                        .single()
                assertEquals("Eolent.Validation.Invalid", item.get("code").stringValue())
                assertEquals(pointer, item.get("pointer").stringValue())
            }
        }

        /**
         * A receiver that keeps failing: the delivery is retried with doubling waits, and when every attempt has failed for
         * the pause period the subscription is set inactive and its paused event is published. On a controlled clock.
         */
        @Test
        fun `a round's due deliveries are one per subscription, so a backlog does not starve the others`() {
            val busy = UUID.fromString(subscribe("/slow/busy").body!!.get("id").stringValue())
            val quiet = UUID.fromString(subscribe("/slow/quiet").body!!.get("id").stringValue())
            // Due tomorrow, read as of tomorrow: the application's own dispatcher, at the real time, leaves them alone.
            val later = Instant.now().plusSeconds(86_400).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            val deliveries =
                listOf(busy, busy, busy, quiet).mapIndexed { i, subscription ->
                    pending(subscription, later.plusSeconds(i.toLong())).also(store::insertDelivery)
                }
            val due = store.due(later.plusSeconds(10), 2)
            assertEquals(setOf(busy, quiet), due.map { it.subscriptionId }.toSet())
            assertEquals(deliveries.first().id, due.single { it.subscriptionId == busy }.id, "a subscription's earliest goes first")
        }

        private fun pending(
            subscription: UUID,
            at: Instant,
        ) = Delivery(
            id = UUID.randomUUID(),
            subscriptionId = subscription,
            tenantId = TENANT_A.id,
            eventId = UUID.randomUUID(),
            eventType = "widgets.widget.created",
            eventJson = "{}",
            status = DeliveryStatus.PENDING,
            attempts = 0,
            createdAt = at,
            nextAttemptAt = at,
        )

        @Test
        fun `one delivery of a subscription is in flight at a time, across instances`() {
            val subscription = UUID.fromString(subscribe("/slow/one").body!!.get("id").stringValue())
            // Due tomorrow, so the application's own dispatcher leaves them alone; take() does not look at the time.
            val later = Instant.now().plusSeconds(86_400).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            val (first, second) =
                (1..2).map {
                    Delivery(
                        id = UUID.randomUUID(),
                        subscriptionId = subscription,
                        tenantId = TENANT_A.id,
                        eventId = UUID.randomUUID(),
                        eventType = "widgets.widget.created",
                        eventJson = "{}",
                        status = DeliveryStatus.PENDING,
                        attempts = 0,
                        createdAt = later,
                        nextAttemptAt = later,
                    ).also(store::insertDelivery)
                }
            val now = Instant.now()
            assertTrue(store.take(first, now), "the first delivery is taken")
            // Another instance that also found nothing in flight: the subscription's mark refuses it.
            assertFalse(store.take(second, now), "a second delivery of the same subscription was taken while one is in flight")
            assertTrue(store.finish(first.copy(status = DeliveryStatus.DELIVERING), now, false, 503, "answered 503", later, now))
            assertTrue(store.take(second, now), "the mark went with the first attempt's end")
        }

        @Test
        fun `the late end of a released attempt does not close the attempt that took the delivery again`() {
            val subscription = UUID.fromString(subscribe("/slow/late").body!!.get("id").stringValue())
            val later = Instant.now().plusSeconds(86_400).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            val delivery =
                Delivery(
                    id = UUID.randomUUID(),
                    subscriptionId = subscription,
                    tenantId = TENANT_A.id,
                    eventId = UUID.randomUUID(),
                    eventType = "widgets.widget.created",
                    eventJson = "{}",
                    status = DeliveryStatus.PENDING,
                    attempts = 0,
                    createdAt = later,
                    nextAttemptAt = later,
                ).also(store::insertDelivery)
            val firstStart = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            assertTrue(store.take(delivery, firstStart))
            // The instance looked stopped: the attempt is released, and the delivery is taken again with the same count.
            assertEquals(1, store.release(firstStart.plusSeconds(1)))
            val secondStart = firstStart.plusSeconds(2)
            assertTrue(store.take(delivery, secondStart))
            val taken = delivery.copy(status = DeliveryStatus.DELIVERING)
            assertFalse(store.finish(taken, firstStart, true, 200, null, null, secondStart), "the late end closed the new attempt")
            assertTrue(store.finish(taken, secondStart, true, 200, null, null, secondStart), "the new attempt's own end is recorded")
        }

        @Test
        fun `a subscription that keeps failing is retried and then paused`() {
            val now = AtomicInteger(0)
            val start = Instant.now().plusSeconds(3600)
            val clock =
                object : Clock() {
                    override fun getZone(): ZoneId = ZoneOffset.UTC

                    override fun withZone(zone: ZoneId?): Clock = this

                    override fun instant(): Instant = start.plusSeconds(now.get().toLong())
                }
            val dispatcher =
                WebhookDispatcher(
                    store,
                    RecordSecrets(secrets.protector),
                    EolentHttpClients(
                        addresses = OutgoingAddressPolicy(listOf(ExemptAddress("127.0.0.1", Receiver.port)), requireHttps = false),
                    ),
                    unitOfWork,
                    clock,
                    WebhookOptions(retryPeriod = Duration.ofDays(1), pausePeriod = Duration.ofDays(1)),
                )
            val subscription = subscribe("/down/x").body!!.get("id").stringValue()
            publish(TENANT_A.id)
            // The first test of a run starts on a cold JVM, on a shared runner: a longer wait, which a met wait ignores.
            awaitUntil(60) { (jdbc.queryForObject("select count(*) from eolent_webhook_delivery", Int::class.java) ?: 0) == 1 }
            awaitUntil(60) { (jdbc.queryForObject("select max(attempts) from eolent_webhook_delivery", Int::class.java) ?: 0) >= 1 }

            // From here on the controlled clock: retries come later and later until a day has passed.
            fun active() = call("GET", "/api/v1/webhook-subscriptions/$subscription").body!!.get("active").booleanValue()
            var rounds = 0
            while (active() && rounds < 200) {
                // The clock never moves under an attempt: an attempt reads it again after its request, and one that read a later
                // time than its round started with schedules its retry a step later than the next round, which then finds
                // nothing due (the retry wait is capped at the step, one hour) and, with the clock still, waits for nothing.
                // So the previous attempt has recorded its result before the clock moves.
                awaitUntil(60) {
                    (
                        jdbc.queryForObject("select count(*) from eolent_webhook_delivery where status = 'delivering'", Int::class.java)
                            ?: 0
                    ) ==
                        0
                }
                now.addAndGet(3600)
                // A round starts nothing while a slot is held: by an attempt of the application's own dispatcher, or by the
                // previous round's, which holds it a little after its result is recorded (no row shows that). So the round is
                // repeated at the same time until it starts an attempt, or the subscription has been paused.
                awaitUntil(60) { dispatcher.round() > 0 || !active() }
                rounds++
            }
            assertFalse(
                call("GET", "/api/v1/webhook-subscriptions/$subscription").body!!.get("active").booleanValue(),
                "not paused after $rounds rounds",
            )
            val paused =
                jdbc.queryForObject(
                    "select count(*) from eolent_outbox where type = 'webhooks.subscription.paused'",
                    Int::class.java,
                )
            assertEquals(1, paused)
            assertTrue(Receiver.at("/down/x").size >= 2, "the delivery was retried")
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
