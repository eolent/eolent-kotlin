package com.eolentislabs.eolent.kernel.mail

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem

/**
 * An e-mail that a module queues (hub `spec/mail.md` section 1).
 *
 * [key] is 1 to 255 visible ASCII characters chosen by the caller; a second message with a key already used in the tenant
 * queues nothing, and a key never holds personal data. [to] holds one to [MailLimits.MAX_RECIPIENTS] plain `local@domain`
 * addresses; the subject is non-empty, at most 255 characters and has no line break.
 */
public data class MailMessage(
    val key: String,
    val to: List<String>,
    val subject: String,
    val text: String,
    val html: String? = null,
    val replyTo: String? = null,
) {
    /** Throws `400 Eolent.Validation` (one item per violation) when the message breaks a rule of `spec/mail.md` section 1. */
    public fun validate() {
        val items = mutableListOf<ValidationItem>()
        if (!validKey()) items += invalid("/key")
        validateRecipients(items)
        if (!validSubject()) items += invalid("/subject")
        if (text.isBlank()) items += ValidationItem(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/text"))
        if (replyTo != null && !MailLimits.isAddress(replyTo)) items += invalid("/replyTo")
        if (items.isNotEmpty()) throw ValidationException(items)
    }

    private fun validKey(): Boolean = key.length in 1..MailLimits.MAX_KEY_LENGTH && key.none { it < '!' || it > '~' }

    private fun validSubject(): Boolean =
        subject.isNotBlank() && subject.length <= MailLimits.MAX_SUBJECT_LENGTH &&
            subject.none { it == '\r' || it == '\n' || it == '\u0000' }

    private fun validateRecipients(items: MutableList<ValidationItem>) {
        if (to.isEmpty() || to.size > MailLimits.MAX_RECIPIENTS) {
            items += invalid("/to")
            return
        }
        to.forEachIndexed { index, address -> if (!MailLimits.isAddress(address)) items += invalid("/to/$index") }
    }

    private fun invalid(pointer: String) = ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(pointer))

    // Never the addresses, subject or bodies: a logged message names nothing of its content.
    override fun toString(): String = "MailMessage(key=$key)"
}

/** The limits of a message and the address rule (`spec/mail.md` section 1). */
public object MailLimits {
    public const val MAX_KEY_LENGTH: Int = 255
    public const val MAX_RECIPIENTS: Int = 50
    public const val MAX_SUBJECT_LENGTH: Int = 255
    private const val MAX_ADDRESS_LENGTH = 254

    private val ADDRESS =
        Regex(
            "^[A-Za-z0-9._%+\\-]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9\\-]{0,61}[A-Za-z0-9])?" +
                "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9\\-]{0,61}[A-Za-z0-9])?)+$",
        )

    /**
     * True for a single plain mailbox `local@domain`: ASCII letters, digits and `. _ % + -` in the local part, a dotted domain,
     * at most 254 characters, nothing else (no display name, comment, group, quoted string or control character).
     */
    public fun isAddress(value: String?): Boolean = value != null && value.length in 1..MAX_ADDRESS_LENGTH && ADDRESS.matches(value)
}

/** What queuing a message did. */
public enum class MailQueueResult {
    /** The message is queued in the unit of work and is sent once it commits. */
    QUEUED,

    /** The key was already used in this tenant: nothing was queued, the first message stays. */
    ALREADY_QUEUED,

    /** The mail module is not installed: nothing was queued. */
    NOT_AVAILABLE,
}

/**
 * The one way a module sends e-mail (hub ADR 0027, `spec/mail.md`). The message is written in the caller's unit of work, in
 * the same transaction as the caller's change, and delivered after the commit; a rolled-back unit of work sends nothing.
 * Without the mail module the sender validates and queues nothing ([UnavailableMailSender]).
 */
public interface MailSender {
    /**
     * Queues [message] in the current unit of work ([com.eolentislabs.eolent.kernel.persistence.UnitOfWork.run]).
     *
     * @throws ValidationException `400 Eolent.Validation`: the message breaks a rule of [MailMessage].
     * @throws IllegalStateException the call is not inside a unit of work.
     */
    public fun queue(message: MailMessage): MailQueueResult
}

/** The sender of an application without the mail module: it validates the message and queues nothing. */
public class UnavailableMailSender : MailSender {
    override fun queue(message: MailMessage): MailQueueResult {
        message.validate()
        return MailQueueResult.NOT_AVAILABLE
    }
}
