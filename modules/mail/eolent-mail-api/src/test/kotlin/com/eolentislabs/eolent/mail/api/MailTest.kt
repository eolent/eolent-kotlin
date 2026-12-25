package com.eolentislabs.eolent.mail.api

import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.mail.MailAttachment
import com.eolentislabs.eolent.kernel.mail.MailMessage
import com.eolentislabs.eolent.kernel.mail.MailQueueResult
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.mail.application.MailFailure
import com.eolentislabs.eolent.mail.application.MailSettingsResolver
import com.eolentislabs.eolent.mail.application.MailStatus
import com.eolentislabs.eolent.mail.application.MailStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val TENANT_A = TenantInfo(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), "alpha", TenantStatus.ACTIVE, "Alpha")
private val TENANT_B = TenantInfo(UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f"), "beta", TenantStatus.ACTIVE, "Beta")

/** The events of the module, as the subscribers of the outbox see them. */
class SeenEvents : EventSubscriber {
    val events = ConcurrentLinkedQueue<EventEnvelope>()
    override val eventTypes: Set<String> = setOf(EventSubscriber.ALL_TYPES)

    override fun handle(envelope: EventEnvelope) {
        if (envelope.type.startsWith("mail.")) events += envelope
    }
}

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class MailTestApplication {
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
            ): Set<PermissionName> = emptySet()

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun hostGrants(principalId: UUID): Set<PermissionName> = emptySet()

            override fun isHostAdministrator(principalId: UUID) = false
        }

    @Bean
    open fun seenEvents(): SeenEvents = SeenEvents()
}

object TestRelay {
    val server = FakeSmtpServer()

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("eolent.outgoing-addresses.exempt") { "127.0.0.1:${server.port}" }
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
    }
}

/** The mail module (hub spec/mail.md sections 1 to 5) on a real database, with a relay on the loopback. */
@SpringBootTest(
    classes = [MailTestApplication::class],
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.secrets.inline-keys.k1=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "eolent.secrets.current-key=k1",
        "eolent.mail.poll-interval=PT0.05S",
        "eolent.mail.retry-delay=PT0.1S",
        "eolent.mail.max-retry-delay=PT0.2S",
        "eolent.mail.max-attempts=3",
        // A list for the client mail is valid: the transport names the client through EolentHttpClients.addressPolicy.
        "eolent.outgoing-addresses.clients.mail.allowed-networks=10.20.0.0/16",
        "eolent.data.outbox.poll-interval=PT0.05S",
    ],
)
class MailTest
    @Autowired
    constructor(
        private val sender: MailSender,
        private val unitOfWork: UnitOfWork,
        private val settings: Settings,
        private val jdbc: JdbcTemplate,
        private val store: MailStore,
        private val seen: SeenEvents,
    ) {
        private val relay = TestRelay.server
        private val logs = ConcurrentLinkedQueue<String>()
        private val handler =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    logs += record.message.orEmpty() + (record.thrown?.let { " ${it.javaClass.name}: ${it.message}" } ?: "")
                }

                override fun flush() = Unit

                override fun close() = Unit
            }

        companion object {
            const val TIMEOUT_NANOS = 20_000_000_000L
            const val POLL_MILLIS = 25L
            const val SETTLE_MILLIS = 500L

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                TestRelay.register(registry)
            }
        }

        @BeforeEach
        fun configure() {
            jdbc.update("delete from eolent_mail_message")
            relay.caught.clear()
            relay.rejectWith = null
            seen.events.clear()
            logs.clear()
            Logger.getLogger("").addHandler(handler)
            val global = SettingContext(null)
            settings.set("Mail.Smtp.Host", SettingLevel.GLOBAL, ManifestValue.Text("127.0.0.1"), global)
            settings.set("Mail.Smtp.Port", SettingLevel.GLOBAL, ManifestValue.Integer(relay.port.toLong()), global)
            settings.set("Mail.Smtp.Security", SettingLevel.GLOBAL, ManifestValue.Text("none"), global)
            settings.set("Mail.Sender.Address", SettingLevel.GLOBAL, ManifestValue.Text("noreply@example.test"), global)
            settings.set("Mail.Sender.Name", SettingLevel.GLOBAL, ManifestValue.Text("The Operator"), global)
            settings.set("Mail.Sender.TenantDomains", SettingLevel.GLOBAL, ManifestValue.Text("alpha.example"), global)
            for (tenant in listOf(TENANT_A, TENANT_B)) {
                for (name in listOf("Mail.Sender.Address", "Mail.Sender.Name")) {
                    settings.remove(name, SettingLevel.TENANT, SettingContext(tenant.id))
                }
            }
        }

        @AfterEach
        fun detach() {
            Logger.getLogger("").removeHandler(handler)
        }

        private fun message(
            key: String,
            subject: String = "Your order is ready",
            to: List<String> = listOf("anna@customer.example"),
        ) = MailMessage(key, to, subject, "The body of the message", html = "<p>The body of the message</p>")

        private fun queue(
            tenant: TenantInfo?,
            message: MailMessage,
        ): MailQueueResult {
            val run = { unitOfWork.run { sender.queue(message) } }
            return if (tenant != null) TenantContext.inTenant(tenant.id, run) else TenantContext.run(null, null, run)
        }

        private fun statusOf(key: String): Pair<String, String?>? =
            jdbc
                .query("select status, last_reason from eolent_mail_message where message_key = ?", { rs, _ ->
                    rs.getString(1) to
                        rs.getString(2)
                }, key)
                .firstOrNull()

        private fun awaitStatus(
            key: String,
            status: MailStatus,
        ): Pair<String, String?> {
            val until = System.nanoTime() + TIMEOUT_NANOS
            while (statusOf(key)?.first != status.code) {
                check(System.nanoTime() < until) { "The message did not become ${status.code}: ${statusOf(key)}" }
                Thread.sleep(POLL_MILLIS)
            }
            return statusOf(key)!!
        }

        // The outbox hands events over in the background, so one of an earlier test's message can still arrive after the
        // list was cleared: an event is picked by the key of the message the test queued. Each test therefore uses keys
        // that no other test in this class uses.
        private fun awaitEvent(
            type: String,
            key: String,
        ): EventEnvelope {
            val until = System.nanoTime() + TIMEOUT_NANOS
            while (true) {
                val found = seen.events.firstOrNull { it.type == type && it.data.get("key")?.asString() == key }
                if (found != null) return found
                check(System.nanoTime() < until) { "No $type event for $key: ${seen.events.map { it.type }}" }
                Thread.sleep(POLL_MILLIS)
            }
        }

        @Test
        fun `a queued message arrives once from the sender with a Message-Id, and the sent event names no address`() {
            assertEquals(MailQueueResult.QUEUED, queue(TENANT_A, message("order-1")))
            awaitStatus("order-1", MailStatus.SENT)
            val caught = relay.caught.single()
            assertEquals("noreply@example.test", caught.from)
            assertEquals(listOf("anna@customer.example"), caught.recipients)
            assertTrue(caught.data.contains("From: The Operator <noreply@example.test>"), caught.data)
            assertTrue(Regex("Message-ID: <[0-9a-f]{32}@example.test>").containsMatchIn(caught.data), caught.data)
            assertFalse(caught.data.contains("order-1"), "the key never reaches a header")
            assertTrue(caught.data.contains("Subject: Your order is ready"))

            val event = awaitEvent("mail.message.sent", "order-1")
            assertEquals(TENANT_A.id, event.context.tenantId)
            assertEquals("order-1", event.data.get("key").asString())
            assertEquals(1, event.data.get("recipientCount").asInt())
            assertFalse(event.toJson().contains("customer.example"))
            // Content is erased when the message ends; the key stays, so it still blocks a repeat.
            val row =
                jdbc.queryForMap(
                    "select recipients, subject, body_text, body_html, ended_at is not null as ended from eolent_mail_message",
                )
            assertNull(row["recipients"])
            assertNull(row["subject"])
            assertNull(row["body_text"])
            assertNull(row["body_html"])
            assertEquals(MailQueueResult.ALREADY_QUEUED, queue(TENANT_A, message("order-1", subject = "Another")))
            Thread.sleep(SETTLE_MILLIS)
            assertEquals(1, relay.caught.size)
        }

        @Test
        fun `copies and attachments are stored with the message, sent, and erased with it, and a blind copy is in no header`() {
            val file = MailAttachment("quote.pdf", "application/pdf", ByteArray(2048) { it.toByte() })
            val rich =
                MailMessage(
                    "rich-1",
                    listOf("anna@customer.example"),
                    "Quote",
                    "See attached",
                    cc = listOf("boss@customer.example"),
                    bcc = listOf("secret@customer.example"),
                    attachments = listOf(file),
                )
            assertEquals(MailQueueResult.QUEUED, queue(TENANT_A, rich))
            assertEquals(1, jdbc.queryForObject("select count(*) from eolent_mail_attachment", Int::class.java))
            awaitStatus("rich-1", MailStatus.SENT)
            val caught = relay.caught.single()
            assertEquals(
                listOf("anna@customer.example", "boss@customer.example", "secret@customer.example"),
                caught.recipients,
            )
            assertTrue(caught.data.contains("Cc: boss@customer.example"), caught.data)
            assertFalse(caught.data.contains("secret@customer.example"), "a blind copy is in no header")
            assertTrue(
                Regex("Content-Disposition: attachment;\\s*filename=\"?quote\\.pdf", RegexOption.IGNORE_CASE).containsMatchIn(caught.data),
            )
            val event = awaitEvent("mail.message.sent", "rich-1")
            assertEquals(3, event.data.get("recipientCount").asInt())
            assertFalse(event.toJson().contains("customer.example"))
            // Everything of the content is gone when the message ends: the copies, the files.
            assertEquals(0, jdbc.queryForObject("select count(*) from eolent_mail_attachment", Int::class.java))
            val row = jdbc.queryForMap("select cc_recipients, bcc_recipients, attachment_count from eolent_mail_message")
            assertNull(row["cc_recipients"])
            assertNull(row["bcc_recipients"])
            assertEquals(0, (row["attachment_count"] as Number).toInt())
        }

        @Test
        fun `the same key queues nothing in the tenant, keeps the first message, and is another message in another tenant`() {
            relay.rejectWith = "451 not now"
            assertEquals(MailQueueResult.QUEUED, queue(TENANT_A, message("same", subject = "First")))
            assertEquals(MailQueueResult.ALREADY_QUEUED, queue(TENANT_A, message("same", subject = "Second")))
            assertEquals(MailQueueResult.QUEUED, queue(TENANT_B, message("same", subject = "Third")))
            assertEquals(2, jdbc.queryForObject("select count(*) from eolent_mail_message", Int::class.java))
            assertEquals(
                "First",
                jdbc.queryForObject(
                    "select subject from eolent_mail_message where message_key = 'same' order by created_at limit 1",
                    String::class.java,
                ),
            )
            relay.rejectWith = null
            val until = System.nanoTime() + TIMEOUT_NANOS
            while (relay.caught.size < 2) {
                check(System.nanoTime() < until) { "Both messages should have arrived" }
                Thread.sleep(POLL_MILLIS)
            }
            assertEquals(setOf("First", "Third"), relay.caught.map { Regex("Subject: (\\w+)").find(it.data)!!.groupValues[1] }.toSet())
        }

        @Test
        fun `a unit of work that is rolled back queues and sends nothing`() {
            assertFailsWith<IllegalStateException> {
                TenantContext.inTenant(TENANT_A.id) {
                    unitOfWork.run {
                        sender.queue(message("rolled-back"))
                        error("the caller's change failed")
                    }
                }
            }
            Thread.sleep(SETTLE_MILLIS)
            assertNull(statusOf("rolled-back"))
            assertTrue(relay.caught.isEmpty())
        }

        @Test
        fun `a message that breaks the rules is refused with a validation error and nothing is queued`() {
            val bad =
                listOf(
                    message("k", subject = "line one\r\nBcc: x@y.example"),
                    message("k", to = listOf("not an address")),
                    message("k", to = listOf("Anna <anna@customer.example>")),
                    message("k", to = List(51) { "a$it@customer.example" }),
                    message("k", to = emptyList()),
                    message("k with space"),
                    message("k", subject = "x".repeat(256)),
                    MailMessage("k", listOf("a@customer.example"), "s", " "),
                )
            for (invalid in bad) {
                assertFailsWith<ValidationException> { queue(TENANT_A, invalid) }
            }
            assertEquals(0, jdbc.queryForObject("select count(*) from eolent_mail_message", Int::class.java))
            assertFailsWith<IllegalStateException> { sender.queue(message("outside-a-unit-of-work")) }
        }

        @Test
        fun `with no relay set the message ends as failed with not-configured and the failed event says why`() {
            settings.remove("Mail.Smtp.Host", SettingLevel.GLOBAL, SettingContext(null))
            queue(TENANT_A, message("no-relay"))
            assertEquals(MailStatus.FAILED.code to MailFailure.NOT_CONFIGURED, awaitStatus("no-relay", MailStatus.FAILED))
            val event = awaitEvent("mail.message.failed", "no-relay")
            assertEquals(MailFailure.NOT_CONFIGURED, event.data.get("reason").asString())
            assertTrue(relay.caught.isEmpty())
        }

        @Test
        fun `a temporary failure is retried and a message that keeps failing ends as failed after the attempts`() {
            relay.rejectWith = "451 not now"
            queue(TENANT_A, message("flaky"))
            assertEquals(MailStatus.FAILED.code to MailFailure.RELAY_UNAVAILABLE, awaitStatus("flaky", MailStatus.FAILED))
            assertEquals(3, jdbc.queryForObject("select attempts from eolent_mail_message", Int::class.java))
            queue(TENANT_A, message("recovers"))
            relay.rejectWith = null
            awaitStatus("recovers", MailStatus.SENT)
        }

        @Test
        fun `a permanent refusal by the relay ends the message at once as rejected`() {
            relay.rejectWith = "550 no"
            queue(TENANT_A, message("refused"))
            assertEquals(MailStatus.FAILED.code to MailFailure.REJECTED, awaitStatus("refused", MailStatus.FAILED))
            assertEquals(1, jdbc.queryForObject("select attempts from eolent_mail_message", Int::class.java))
        }

        @Test
        fun `a tenant sender applies only in a domain the operator lists, otherwise the global one is used`() {
            settings.set("Mail.Sender.Address", SettingLevel.TENANT, ManifestValue.Text("shop@alpha.example"), SettingContext(TENANT_A.id))
            settings.set("Mail.Sender.Address", SettingLevel.TENANT, ManifestValue.Text("shop@beta.example"), SettingContext(TENANT_B.id))
            queue(TENANT_A, message("from-a"))
            queue(TENANT_B, message("from-b"))
            awaitStatus("from-a", MailStatus.SENT)
            awaitStatus("from-b", MailStatus.SENT)
            val senders = relay.caught.map { it.from }.toSet()
            assertEquals(setOf("shop@alpha.example", "noreply@example.test"), senders)
            val warning = logs.single { it.contains("is not in a domain of Mail.Sender.TenantDomains") }
            assertTrue(warning.contains(TENANT_B.id.toString()))
            assertFalse(warning.contains("beta.example"), "the log names the tenant and the setting, never the address")
        }

        @Test
        fun `a message queued with no tenant is a host message with the host events`() {
            queue(null, message("host-1"))
            awaitStatus("host-1", MailStatus.SENT)
            val event = awaitEvent("mail.host-message.sent", "host-1")
            assertNull(event.context.tenantId)
        }

        @Test
        fun `unencrypted mail is refused when the deployment is a production one`() {
            val production = MailSettingsResolver(settings, allowUnencrypted = false)
            assertEquals(MailFailure.TLS_REQUIRED, production.resolve(TENANT_A.id).failure)
            assertNotNull(MailSettingsResolver(settings, allowUnencrypted = true).resolve(TENANT_A.id).mail)
        }

        @Test
        fun `no address, subject or body appears in a log, and the prune job removes ended messages`() {
            relay.rejectWith = "550 anna@customer.example is unknown"
            queue(TENANT_A, message("log-1", subject = "Confidential subject"))
            awaitStatus("log-1", MailStatus.FAILED)
            queue(TENANT_A, message("log-2", subject = "Confidential subject"))
            Thread.sleep(SETTLE_MILLIS)
            val text = logs.joinToString("\n")
            for (secret in listOf("anna@customer.example", "Confidential subject", "The body of the message", "noreply@example.test")) {
                assertFalse(text.contains(secret), "the log holds \"$secret\":\n$text")
            }
            val ended = jdbc.queryForObject("select count(*) from eolent_mail_message where ended_at is not null", Int::class.java)!!
            assertTrue(ended >= 1)
            assertEquals(ended, store.prune(Instant.now().plusSeconds(60), 100))
            assertNull(statusOf("log-1"))
        }
    }
