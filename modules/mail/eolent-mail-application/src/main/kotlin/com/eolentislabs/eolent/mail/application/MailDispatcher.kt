package com.eolentislabs.eolent.mail.application

import com.eolentislabs.eolent.kernel.events.SystemComponent
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.time.Clock
import java.util.UUID
import java.util.concurrent.Semaphore

/**
 * Works through due messages: holds each with a conditional update (so two instances never send the same attempt at once),
 * sends it through the [MailTransport], and records the outcome. A temporary failure waits with a doubling backoff; a
 * permanent one, or the last attempt, ends the message as failed. When a message ends, its addresses, subject and bodies are
 * erased, and `mail.message.sent` or `mail.message.failed` (`mail.host-message.*` for the host) is published with the id, the
 * key, the recipient count and the reason, never an address. Nothing here puts an address, subject or body in a log.
 */
public class MailDispatcher(
    private val store: MailStore,
    private val resolver: MailSettingsResolver,
    private val transport: MailTransport,
    private val unitOfWork: UnitOfWork,
    private val clock: Clock = Clock.systemUTC(),
    private val options: MailOptions = MailOptions(),
) {
    private val logger = System.getLogger(MailDispatcher::class.java.name)
    private val slots = Semaphore(options.maxConcurrentSends)

    /**
     * One round: the messages due now, each held and then sent on its own virtual thread, at most
     * [MailOptions.maxConcurrentSends] at once. Returns how many started.
     */
    public fun round(): Int {
        val free = slots.availablePermits()
        if (free <= 0) return 0
        val now = clock.instant()
        var started = 0
        for (mail in store.due(now, free * DUE_FACTOR)) {
            if (!slots.tryAcquire()) break
            if (store.take(mail, now + options.sendTimeout.multipliedBy(HOLD_FACTOR))) {
                started++
                Thread.ofVirtual().start {
                    try {
                        attempt(mail)
                    } finally {
                        slots.release()
                    }
                }
            } else {
                slots.release()
            }
        }
        return started
    }

    // Whatever goes wrong while sending, the relay did not accept the message, so it is a temporary failure and the one rule
    // below decides what happens next.
    @Suppress("TooGenericExceptionCaught")
    private fun attempt(mail: StoredMail) {
        val result =
            try {
                send(mail)
            } catch (exception: Exception) {
                // The type only: an exception's text may hold an address.
                logger.log(System.Logger.Level.WARNING, "Mail message ${mail.id} could not be sent (${exception.javaClass.simpleName})")
                MailSendResult.temporary(MailFailure.RELAY_UNAVAILABLE)
            }
        // One rule for every path: an accepted message is recorded as sent and never rescheduled; a permanent failure, or the
        // last attempt, ends it as failed; anything else waits. A failure of the database here leaves the message held: it is
        // taken over when the hold ends (the same Message-Id lets the relay see a repeat).
        try {
            val failedAttempts = mail.attempts + 1
            when {
                result.sent -> {
                    end(mail, MailStatus.SENT, null)
                }

                result.permanent || failedAttempts >= options.maxAttempts -> {
                    end(
                        mail,
                        MailStatus.FAILED,
                        result.reason ?: MailFailure.RELAY_UNAVAILABLE,
                    )
                }

                else -> {
                    store.retryLater(
                        mail,
                        result.reason ?: MailFailure.RELAY_UNAVAILABLE,
                        clock.instant() + options.retryAfter(mail.attempts),
                    )
                }
            }
        } catch (exception: RuntimeException) {
            logger.log(
                System.Logger.Level.WARNING,
                "The outcome of mail message ${mail.id} could not be recorded (${exception.javaClass.simpleName}); " +
                    "a later round takes it over",
            )
        }
    }

    private fun send(mail: StoredMail): MailSendResult {
        val resolution = inScope(mail.tenantId) { resolver.resolve(mail.tenantId) }
        val settings = resolution.mail ?: return MailSendResult.permanently(resolution.failure ?: MailFailure.NOT_CONFIGURED)
        val outgoing =
            OutgoingMail(
                MessageIds.of(mail.tenantKey, mail.key, settings.fromAddress),
                settings.fromAddress,
                settings.fromName,
                mail.recipients.orEmpty(),
                mail.subject.orEmpty(),
                mail.text.orEmpty(),
                mail.html,
                mail.replyTo,
                mail.cc.orEmpty(),
                mail.bcc.orEmpty(),
                if (mail.attachmentCount > 0) store.attachments(mail.id) else emptyList(),
            )
        return transport.send(outgoing, settings.smtp)
    }

    private fun end(
        mail: StoredMail,
        status: MailStatus,
        reason: String?,
    ) {
        val type =
            (if (mail.tenantId == null) "mail.host-message." else "mail.message.") + if (status == MailStatus.SENT) "sent" else "failed"
        val component = SystemComponent("mail.dispatcher")
        inScope(mail.tenantId) {
            SystemComponent.run(component) {
                unitOfWork.run { outbox ->
                    if (store.end(mail, status, reason, clock.instant())) {
                        val data =
                            mutableMapOf<String, Any?>(
                                "messageId" to mail.id.toString(),
                                "key" to mail.key,
                                "recipientCount" to mail.recipientCount,
                            )
                        if (status == MailStatus.FAILED) data["reason"] = reason
                        outbox.publish(type, data, mail.id.toString())
                    }
                }
            }
        }
    }

    private fun <T> inScope(
        tenantId: UUID?,
        block: () -> T,
    ): T = if (tenantId != null) TenantContext.inTenant(tenantId, block) else TenantContext.run(null, null, block)

    private companion object {
        // Held for twice the send timeout, as a delivery's attempt is: a longer hold belongs to an instance that stopped.
        // The send timeout applies to each step of a conversation (connect, each read and write), so a slow but progressing send
        // takes several of them: the hold covers that, and a message sent again after it still carries the same Message-Id.
        const val HOLD_FACTOR = 6L
        const val DUE_FACTOR = 4
    }
}
