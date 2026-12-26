package com.eolentislabs.eolent.mail.api

import com.eolentislabs.eolent.http.ExemptAddress
import com.eolentislabs.eolent.http.OutgoingAddressPolicy
import com.eolentislabs.eolent.kernel.mail.MailAttachment
import com.eolentislabs.eolent.mail.application.MailFailure
import com.eolentislabs.eolent.mail.application.MailOptions
import com.eolentislabs.eolent.mail.application.MailSendResult
import com.eolentislabs.eolent.mail.application.OutgoingMail
import com.eolentislabs.eolent.mail.application.SmtpSettings
import com.eolentislabs.eolent.mail.infrastructure.AngusMailTransport
import com.eolentislabs.eolent.mail.infrastructure.MailTls
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The SMTP transport against a relay on the loopback: STARTTLS required, the certificate checked, the address check, the failure kinds. */
class AngusMailTransportTest {
    @TempDir
    lateinit var folder: Path

    private val options = MailOptions(sendTimeout = Duration.ofSeconds(10))

    private fun mail(
        subject: String = "Hello",
        html: String? = null,
        fromName: String? = null,
    ) = OutgoingMail(
        "abc123@example.test",
        "noreply@example.test",
        fromName,
        listOf("anna@example.test", "anna@example.test"),
        subject,
        "Body text",
        html,
        null,
    )

    private fun transport(
        server: FakeSmtpServer,
        host: String = "localhost",
        authorities: Path? = null,
    ) = AngusMailTransport(
        OutgoingAddressPolicy(exempt = listOf(ExemptAddress(host, server.port))).forClient(AngusMailTransport.CLIENT_NAME),
        options,
        MailTls.socketFactory(authorities, checkRevocation = true),
    )

    private fun starttls(
        server: FakeSmtpServer,
        host: String = "localhost",
        authorities: Path? = null,
        outgoing: OutgoingMail = mail(),
        user: String? = null,
        password: String? = null,
    ): MailSendResult = transport(server, host, authorities).send(outgoing, SmtpSettings(host, server.port, true, user, password))

    @Test
    fun `STARTTLS with a certificate from a trusted authority delivers once, encrypted, from the sender and to each address once`() {
        val certificate = TestCertificate(folder)
        FakeSmtpServer(tls = certificate.sslContext()).use { server ->
            val outgoing = mail(html = "<p>Hi</p>", fromName = "Příliš Žluťoučký")
            val result = starttls(server, authorities = certificate.pem, outgoing = outgoing)
            assertTrue(result.sent)
            val caught = server.caught.single()
            assertTrue(caught.encrypted)
            assertEquals("noreply@example.test", caught.from)
            assertEquals(listOf("anna@example.test"), caught.recipients)
            assertTrue(caught.data.contains("Message-ID: <abc123@example.test>"), caught.data)
            assertTrue(caught.data.contains("Subject: Hello"))
            assertTrue(caught.data.contains("multipart/alternative"))
            // A name that is not plain ASCII is encoded (RFC 2047), never sent raw.
            assertFalse(caught.data.contains("Příliš"))
            assertTrue(caught.data.contains("=?UTF-8?"))
        }
    }

    @Test
    fun `a login is never sent on a connection that is not encrypted`() {
        FakeSmtpServer(credentials = "user" to "secret").use { server ->
            val host = "relay.example.test"
            val result = transport(server, host).send(mail(), SmtpSettings(host, server.port, false, "user", "secret"))
            assertFalse(result.sent)
            assertTrue(result.permanent)
            assertEquals(MailFailure.TLS_REQUIRED, result.reason)
            assertTrue(server.caught.isEmpty())
            assertTrue(server.clearText.none { it.contains("AUTH", ignoreCase = true) })
        }
    }

    @Test
    fun `copies go in the Cc header, a blind copy only in the envelope, an address in two lists once, and a file arrives named`() {
        val certificate = TestCertificate(folder)
        FakeSmtpServer(tls = certificate.sslContext()).use { server ->
            val outgoing =
                OutgoingMail(
                    "abc123@example.test",
                    "noreply@example.test",
                    null,
                    listOf("anna@example.test"),
                    "Hello",
                    "Body text",
                    null,
                    null,
                    listOf("boss@example.test"),
                    listOf("secret@example.test", "ANNA@example.test"),
                    listOf(
                        MailAttachment("report.txt", "text/plain", "attachment-content".toByteArray()),
                        MailAttachment("zpráva.txt", "text/plain", "b".toByteArray()),
                        MailAttachment("n".repeat(251) + ".txt", "text/plain", "c".toByteArray()),
                    ),
                )
            assertTrue(starttls(server, authorities = certificate.pem, outgoing = outgoing).sent)
            val caught = server.caught.single()
            assertEquals(listOf("anna@example.test", "boss@example.test", "secret@example.test"), caught.recipients)
            assertTrue(caught.data.contains("Cc: boss@example.test"), caught.data)
            assertFalse(caught.data.contains("secret@example.test"), "a blind copy is in no header")
            assertFalse(caught.data.contains("Bcc:", ignoreCase = true))
            assertTrue(
                Regex("Content-Disposition: attachment;\\s*filename=\"?report\\.txt", RegexOption.IGNORE_CASE).containsMatchIn(caught.data),
            )
            assertTrue(
                caught.data.replace(Regex("\\r?\\n"), "").contains(Base64.getEncoder().encodeToString("attachment-content".toByteArray())),
            )
            assertTrue(
                Regex("filename\\*=(?:UTF-8|ISO-8859-1)''zpr(?:%C3%A1|%E1)va\\.txt", RegexOption.IGNORE_CASE).containsMatchIn(caught.data),
            )
            val unfolded = caught.data.replace(Regex("\\r?\\n[ \\t]+"), "")
            assertTrue((Regex("n{20,}").findAll(unfolded).sumOf { it.value.length }) >= 251, "the name of 255 characters did not arrive")
        }
    }

    @Test
    fun `a certificate from an authority nobody trusts is refused and nothing is sent`() {
        val certificate = TestCertificate(folder)
        FakeSmtpServer(tls = certificate.sslContext()).use { server ->
            val result = starttls(server)
            assertFalse(result.sent)
            assertTrue(result.permanent)
            assertEquals(MailFailure.TLS_REQUIRED, result.reason)
            assertTrue(server.caught.isEmpty())
        }
    }

    @Test
    fun `a certificate for another host name is refused though its authority is trusted`() {
        val certificate = TestCertificate(folder, "dns:other.example")
        FakeSmtpServer(tls = certificate.sslContext()).use { server ->
            val result = starttls(server, authorities = certificate.pem)
            assertEquals(MailFailure.TLS_REQUIRED, result.reason)
            assertTrue(result.permanent)
            assertTrue(server.caught.isEmpty())
        }
    }

    @Test
    fun `a relay that does not offer STARTTLS is refused and no message or login goes in clear`() {
        FakeSmtpServer().use { server ->
            val result = starttls(server, user = "u", password = "secret-password")
            assertEquals(MailFailure.TLS_REQUIRED, result.reason)
            assertTrue(result.permanent)
            assertTrue(server.caught.isEmpty())
            assertTrue(
                server.clearText.none {
                    it.startsWith("MAIL", true) || it.startsWith("AUTH", true) || it.startsWith("RCPT", true)
                },
                server.clearText.toString(),
            )
        }
    }

    @Test
    fun `the login is sent after STARTTLS and a wrong one is a temporary failure`() {
        val certificate = TestCertificate(folder)
        FakeSmtpServer(tls = certificate.sslContext(), credentials = "robot" to "right").use { server ->
            assertTrue(starttls(server, authorities = certificate.pem, user = "robot", password = "right").sent)
            assertEquals("robot", server.caught.single().authenticatedAs)
            val wrong = starttls(server, authorities = certificate.pem, user = "robot", password = "wrong")
            assertFalse(wrong.sent)
            assertFalse(wrong.permanent)
            assertEquals(MailFailure.RELAY_UNAVAILABLE, wrong.reason)
            assertEquals(1, server.caught.size)
        }
    }

    @Test
    fun `an address inside the private networks is refused before any connection`() {
        FakeSmtpServer().use { server ->
            val result =
                AngusMailTransport(
                    OutgoingAddressPolicy().forClient(AngusMailTransport.CLIENT_NAME),
                    options,
                    MailTls.socketFactory(null, true),
                ).send(mail(), SmtpSettings("127.0.0.1", server.port, false, null, null))
            assertEquals(MailFailure.REFUSED_ADDRESS, result.reason)
            assertTrue(result.permanent)
            assertEquals(0, server.connections.get())
        }
    }

    @Test
    fun `an unencrypted relay works when the settings say none`() {
        FakeSmtpServer().use { server ->
            val result = transport(server, "127.0.0.1").send(mail(), SmtpSettings("127.0.0.1", server.port, false, null, null))
            assertTrue(result.sent)
            assertFalse(server.caught.single().encrypted)
        }
    }

    @Test
    fun `a permanent answer ends it and a temporary one is retried later`() {
        FakeSmtpServer(rejectWith = "550 no such user").use { server ->
            val rejected = transport(server, "127.0.0.1").send(mail(), SmtpSettings("127.0.0.1", server.port, false, null, null))
            assertTrue(rejected.permanent)
            assertEquals(MailFailure.REJECTED, rejected.reason)
            server.rejectWith = "451 try later"
            val later = transport(server, "127.0.0.1").send(mail(), SmtpSettings("127.0.0.1", server.port, false, null, null))
            assertFalse(later.permanent)
            assertEquals(MailFailure.RELAY_UNAVAILABLE, later.reason)
            assertNull(server.caught.peek())
        }
    }

    @Test
    fun `a relay that is not there is a temporary failure`() {
        val port = FakeSmtpServer().use { it.port }
        val result =
            AngusMailTransport(
                OutgoingAddressPolicy(exempt = listOf(ExemptAddress("127.0.0.1", port))).forClient(AngusMailTransport.CLIENT_NAME),
                options,
                MailTls.socketFactory(null, true),
            ).send(mail(), SmtpSettings("127.0.0.1", port, false, null, null))
        assertFalse(result.permanent)
        assertEquals(MailFailure.RELAY_UNAVAILABLE, result.reason)
    }
}
