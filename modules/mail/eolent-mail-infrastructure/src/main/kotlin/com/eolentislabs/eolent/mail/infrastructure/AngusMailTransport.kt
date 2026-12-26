package com.eolentislabs.eolent.mail.infrastructure

import com.eolentislabs.eolent.http.OutgoingAddressPolicy
import com.eolentislabs.eolent.http.RefusedAddressException
import com.eolentislabs.eolent.kernel.mail.MailAttachment
import com.eolentislabs.eolent.mail.application.MailFailure
import com.eolentislabs.eolent.mail.application.MailOptions
import com.eolentislabs.eolent.mail.application.MailSendResult
import com.eolentislabs.eolent.mail.application.MailTransport
import com.eolentislabs.eolent.mail.application.OutgoingMail
import com.eolentislabs.eolent.mail.application.SmtpSettings
import jakarta.activation.DataHandler
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.Message
import jakarta.mail.MessagingException
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import jakarta.mail.util.ByteArrayDataSource
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException
import org.eclipse.angus.mail.smtp.SMTPSendFailedException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.UnknownHostException
import java.util.Properties
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory

/**
 * The only code of the module that opens an SMTP connection (hub ADR 0027 rule R1), with Angus Mail behind
 * [MailTransport]. The relay's host goes through the outgoing-address check of the client [CLIENT_NAME] (rule R3), the
 * connection is made to an address that passed (a socket factory that ignores the name it is given), and with STARTTLS
 * the server must offer it and its certificate is checked against the host name (never a fallback to clear text). No
 * protocol log is kept and no exception text leaves this class: the reason is a code.
 */
public class AngusMailTransport(
    /** The address check of the client [CLIENT_NAME] (`EolentHttpClients.addressPolicy`). */
    private val policy: OutgoingAddressPolicy,
    private val options: MailOptions,
    private val tls: SSLSocketFactory,
) : MailTransport {
    @Suppress("CyclomaticComplexMethod")
    override fun send(
        mail: OutgoingMail,
        smtp: SmtpSettings,
    ): MailSendResult {
        // A login is never sent on a connection that is not encrypted: with Mail.Smtp.Security none there is no login.
        if (smtp.user != null && !smtp.startTls) return MailSendResult.permanently(MailFailure.TLS_REQUIRED)
        val pinned =
            try {
                policy.resolver.resolve(smtp.host)
            } catch (_: RefusedAddressException) {
                return MailSendResult.permanently(MailFailure.REFUSED_ADDRESS)
            } catch (_: UnknownHostException) {
                return MailSendResult.temporary(MailFailure.RELAY_UNAVAILABLE)
            }
        val session = Session.getInstance(properties(smtp, mail.fromAddress, pinned))
        return try {
            deliver(session, mail, smtp)
            MailSendResult.OK
        } catch (exception: MessagingException) {
            classify(exception)
        } catch (_: IOException) {
            MailSendResult.temporary(MailFailure.RELAY_UNAVAILABLE)
        } catch (_: java.io.UnsupportedEncodingException) {
            MailSendResult.permanently(MailFailure.REJECTED)
        }
    }

    private fun deliver(
        session: Session,
        mail: OutgoingMail,
        smtp: SmtpSettings,
    ) {
        val message = build(session, mail)
        val transport = session.getTransport("smtp")
        try {
            if (smtp.user != null) {
                transport.connect(smtp.host, smtp.port, smtp.user, smtp.password.orEmpty())
            } else {
                transport.connect(smtp.host, smtp.port, null, null)
            }
            // The envelope holds every recipient once, a blind copy included; no header names a blind copy.
            transport.sendMessage(
                message,
                (mail.to + mail.cc + mail.bcc)
                    .distinctBy { it.lowercase() }
                    .map { InternetAddress(it) }
                    .toTypedArray(),
            )
        } finally {
            // The relay accepted the message at DATA; a failed QUIT does not undo that, so the message is never sent again.
            try {
                transport.close()
            } catch (_: MessagingException) {
                // see above
            }
        }
    }

    private fun properties(
        smtp: SmtpSettings,
        fromAddress: String,
        pinned: Array<InetAddress>,
    ): Properties {
        val timeout = options.sendTimeout.toMillis().toString()
        return Properties().apply {
            put("mail.smtp.host", smtp.host)
            put("mail.smtp.port", smtp.port.toString())
            put("mail.smtp.connectiontimeout", timeout)
            put("mail.smtp.timeout", timeout)
            put("mail.smtp.writetimeout", timeout)
            // The name in EHLO is the sending domain, never the machine's own name.
            put("mail.smtp.localhost", fromAddress.substringAfterLast('@'))
            put("mail.smtp.auth", (smtp.user != null).toString())
            put("mail.smtp.socketFactory", PinnedSocketFactory(pinned, options.sendTimeout.toMillis().toInt()))
            put("mail.smtp.socketFactory.fallback", "false")
            if (smtp.startTls) {
                put("mail.smtp.starttls.enable", "true")
                put("mail.smtp.starttls.required", "true")
                put("mail.smtp.ssl.checkserveridentity", "true")
                put("mail.smtp.ssl.protocols", "TLSv1.2 TLSv1.3")
                put("mail.smtp.ssl.socketFactory", tls)
            }
        }
    }

    private fun build(
        session: Session,
        mail: OutgoingMail,
    ): MimeMessage {
        val message = FixedIdMessage(session, mail.messageId)
        message.setFrom(
            if (mail.fromName !=
                null
            ) {
                InternetAddress(mail.fromAddress, mail.fromName, UTF_8)
            } else {
                InternetAddress(mail.fromAddress)
            },
        )
        message.setRecipients(
            Message.RecipientType.TO,
            mail.to
                .distinctBy { it.lowercase() }
                .map { InternetAddress(it) }
                .toTypedArray(),
        )
        if (mail.cc.isNotEmpty()) {
            message.setRecipients(
                Message.RecipientType.CC,
                mail.cc
                    .distinctBy { it.lowercase() }
                    .map { InternetAddress(it) }
                    .toTypedArray(),
            )
        }
        if (mail.replyTo != null) message.replyTo = arrayOf(InternetAddress(mail.replyTo))
        message.setSubject(mail.subject, UTF_8)
        if (mail.attachments.isEmpty()) {
            if (mail.html == null) message.setText(mail.text, UTF_8) else message.setContent(alternatives(mail))
        } else {
            val mixed = MimeMultipart("mixed")
            mixed.addBodyPart(
                if (mail.html == null) {
                    MimeBodyPart().apply { setText(mail.text, UTF_8) }
                } else {
                    MimeBodyPart().apply { setContent(alternatives(mail)) }
                },
            )
            mail.attachments.forEach { mixed.addBodyPart(attachment(it)) }
            message.setContent(mixed)
        }
        message.saveChanges()
        return message
    }

    // The text and the HTML as alternatives.
    private fun alternatives(mail: OutgoingMail): MimeMultipart {
        val text = MimeBodyPart().apply { setText(mail.text, UTF_8) }
        val html = MimeBodyPart().apply { setText(mail.html, UTF_8, "html") }
        return MimeMultipart("alternative", text, html)
    }

    // The name is encoded as RFC 2231 asks when it is not plain ASCII (the library's default); the sender chooses nothing else.
    private fun attachment(file: MailAttachment): MimeBodyPart =
        MimeBodyPart().apply {
            dataHandler = DataHandler(ByteArrayDataSource(file.content, file.contentType))
            fileName = file.name
            disposition = Part.ATTACHMENT
            // Always Base64: a file's bytes are not text, whatever its type says.
            setHeader("Content-Transfer-Encoding", "base64")
        }

    // A reason is a code: what the relay or the library says may hold an address, so it is read for its kind and dropped.
    private fun classify(exception: MessagingException): MailSendResult {
        var cause: Throwable? = exception
        while (cause != null) {
            if (cause is SSLException) return MailSendResult.permanently(MailFailure.TLS_REQUIRED)
            cause = cause.cause ?: (cause as? MessagingException)?.nextException?.takeIf { it !== cause }
        }
        val text = exception.message.orEmpty()
        return when {
            // The relay does not offer STARTTLS, or the certificate failed the identity check: clear text is never the fallback.
            text.contains("STARTTLS", ignoreCase = true) || text.contains("not trusted", ignoreCase = true) ||
                text.contains("identity", ignoreCase = true) -> MailSendResult.permanently(MailFailure.TLS_REQUIRED)

            exception is AuthenticationFailedException -> MailSendResult.temporary(MailFailure.RELAY_UNAVAILABLE)

            exception is SMTPSendFailedException -> byCode(exception.returnCode)

            exception is SMTPAddressFailedException -> byCode(exception.returnCode)

            else -> MailSendResult.temporary(MailFailure.RELAY_UNAVAILABLE)
        }
    }

    private fun byCode(code: Int): MailSendResult =
        if (code >= PERMANENT) MailSendResult.permanently(MailFailure.REJECTED) else MailSendResult.temporary(MailFailure.RELAY_UNAVAILABLE)

    /** A message with the `Message-ID` the module derived, not the library's own. */
    private class FixedIdMessage(
        session: Session,
        private val id: String,
    ) : MimeMessage(session) {
        override fun updateMessageID() {
            setHeader("Message-ID", "<$id>")
        }
    }

    /** Connects to the addresses that passed the check, whatever name the library asks for, so a second DNS answer changes nothing. */
    private class PinnedSocketFactory(
        private val pinned: Array<InetAddress>,
        private val connectTimeoutMillis: Int,
    ) : SocketFactory() {
        override fun createSocket(): Socket = Socket()

        override fun createSocket(
            host: String?,
            port: Int,
        ): Socket {
            var failure: IOException? = null
            for (address in pinned) {
                val socket = Socket()
                try {
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress(address, port), connectTimeoutMillis)
                    return socket
                } catch (exception: IOException) {
                    failure = exception
                    try {
                        socket.close()
                    } catch (_: IOException) {
                        // the connect failure is the one reported
                    }
                }
            }
            throw failure ?: SocketException("No address to connect to.")
        }

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int,
        ): Socket = createSocket(host, port)

        override fun createSocket(
            host: InetAddress?,
            port: Int,
        ): Socket = createSocket(null as String?, port)

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int,
        ): Socket = createSocket(null as String?, port)
    }

    public companion object {
        /** The name of the outgoing client of the relay (ADR 0025: `eolent.outgoing-addresses.clients.mail.allowed-networks`). */
        public const val CLIENT_NAME: String = "mail"
        private const val UTF_8 = "UTF-8"
        private const val PERMANENT = 500
    }
}
