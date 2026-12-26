package com.eolentislabs.eolent.kernel.mail

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem

/**
 * An e-mail that a module queues (hub `spec/mail.md` section 1, ADR 0032).
 *
 * [key] is 1 to 255 visible ASCII characters chosen by the caller; a second message with a key already used in the tenant
 * queues nothing, and a key never holds personal data. [to] holds one or more plain `local@domain` addresses, [cc] and [bcc]
 * any number more, and the three lists together at most [MailLimits.MAX_RECIPIENTS]. A blind copy is a recipient of the SMTP
 * envelope only: no header names it. An address in two lists is sent once. The subject is non-empty, at most 255 characters
 * and has no line break. [attachments] holds at most [MailLimits.MAX_ATTACHMENTS], together at most
 * [MailLimits.MAX_ATTACHMENT_BYTES] bytes.
 */
public data class MailMessage(
    val key: String,
    val to: List<String>,
    val subject: String,
    val text: String,
    val html: String? = null,
    val replyTo: String? = null,
    val cc: List<String> = emptyList(),
    val bcc: List<String> = emptyList(),
    val attachments: List<MailAttachment> = emptyList(),
) {
    /** Throws `400 Eolent.Validation` (one item per violation) when the message breaks a rule of `spec/mail.md` section 1. */
    public fun validate() {
        val items = mutableListOf<ValidationItem>()
        if (!validKey()) items += invalid("/key")
        validateRecipients(items)
        if (!validSubject()) items += invalid("/subject")
        if (text.isBlank()) items += ValidationItem(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/text"))
        if (replyTo != null && !MailLimits.isAddress(replyTo)) items += invalid("/replyTo")
        validateAttachments(items)
        if (items.isNotEmpty()) throw ValidationException(items)
    }

    /** Every address that receives the message, each once (compared without regard to case), in the order to, cc, bcc. */
    public fun envelopeRecipients(): List<String> = (to + cc + bcc).distinctBy { it.lowercase() }

    private fun validKey(): Boolean = key.length in 1..MailLimits.MAX_KEY_LENGTH && key.none { it < '!' || it > '~' }

    private fun validSubject(): Boolean =
        subject.isNotBlank() && subject.length <= MailLimits.MAX_SUBJECT_LENGTH &&
            subject.none { it == '\r' || it == '\n' || it == '\u0000' }

    private fun validateRecipients(items: MutableList<ValidationItem>) {
        if (to.isEmpty() || to.size + cc.size + bcc.size > MailLimits.MAX_RECIPIENTS) items += invalid("/to")
        addressItems("/to", to, items)
        addressItems("/cc", cc, items)
        addressItems("/bcc", bcc, items)
    }

    private fun addressItems(
        pointer: String,
        addresses: List<String>,
        items: MutableList<ValidationItem>,
    ) {
        if (addresses.size > MailLimits.MAX_RECIPIENTS) return
        addresses.forEachIndexed { index, address -> if (!MailLimits.isAddress(address)) items += invalid("$pointer/$index") }
    }

    private fun validateAttachments(items: MutableList<ValidationItem>) {
        if (attachments.size > MailLimits.MAX_ATTACHMENTS) {
            items += invalid("/attachments")
            return
        }
        var total = 0L
        attachments.forEachIndexed { index, attachment ->
            if (!MailLimits.isAttachmentName(attachment.name)) items += invalid("/attachments/$index/name")
            if (!MailLimits.isContentType(attachment.contentType)) items += invalid("/attachments/$index/contentType")
            total += attachment.size
        }
        if (total > MailLimits.MAX_ATTACHMENT_BYTES) items += invalid("/attachments")
    }

    private fun invalid(pointer: String) = ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(pointer))

    // Never the addresses, subject or bodies, nor anything of an attachment: a logged message names nothing of its content.
    override fun toString(): String = "MailMessage(key=$key)"
}

/**
 * A file attached to a [MailMessage] (ADR 0032): a [name] of 1 to 255 characters with no path separator, double quote or
 * control character, a [contentType] of the form `type/subtype` and its [content]. The sender chooses nothing else; the
 * transport encodes it and marks it as an attachment. A file in the files module is read by the caller and passed as bytes.
 */
public class MailAttachment(
    public val name: String,
    public val contentType: String,
    content: ByteArray,
) {
    private val bytes: ByteArray = content.copyOf()

    /** A copy of the bytes: the attachment is a value, whatever the caller does with its own array afterwards. */
    public val content: ByteArray get() = bytes.copyOf()

    /** The size in bytes, without copying them. */
    public val size: Int get() = bytes.size

    override fun equals(other: Any?): Boolean =
        other is MailAttachment && name == other.name && contentType == other.contentType && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * (31 * name.hashCode() + contentType.hashCode()) + bytes.contentHashCode()

    // Never the name, type, size or content (ADR 0032 rule 1).
    override fun toString(): String = "MailAttachment"
}

/** The limits of a message and the address rule (`spec/mail.md` section 1). */
public object MailLimits {
    public const val MAX_KEY_LENGTH: Int = 255
    public const val MAX_RECIPIENTS: Int = 50
    public const val MAX_SUBJECT_LENGTH: Int = 255
    public const val MAX_ATTACHMENTS: Int = 5
    public const val MAX_ATTACHMENT_NAME_LENGTH: Int = 255

    /** Together, before encoding: 10 MiB. */
    public const val MAX_ATTACHMENT_BYTES: Long = 10L * 1024 * 1024
    private const val MAX_ADDRESS_LENGTH = 254

    private val ADDRESS =
        Regex(
            "^[A-Za-z0-9._%+\\-]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9\\-]{0,61}[A-Za-z0-9])?" +
                "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9\\-]{0,61}[A-Za-z0-9])?)+$",
        )

    private val CONTENT_TYPE = Regex("^[A-Za-z0-9!#$&^_.+\\-]{1,127}/[A-Za-z0-9!#$&^_.+\\-]{1,127}$")

    /** True for an attachment name the transport can write: 1 to 255 characters, no `/`, `\\`, `"` or control character. */
    public fun isAttachmentName(value: String): Boolean =
        value.length in 1..MAX_ATTACHMENT_NAME_LENGTH && value.none { it == '/' || it == '\\' || it == '"' || it < ' ' || it == '\u007f' }

    /** True for `type/subtype` with no parameter, space or control character. */
    public fun isContentType(value: String): Boolean = CONTENT_TYPE.matches(value)

    private const val MAX_INBOUND_ADDRESS_LENGTH = 254
    private const val INBOUND_CHARS = """[^\s@<>(),;:"\\\[\]\u0000-\u001f\u007f]"""
    private val INBOUND_ADDRESS = Regex("^$INBOUND_CHARS{1,64}@$INBOUND_CHARS{1,253}\$")

    /** True for the address of a person on an inbound message: one `local@domain` with no space, bracket, quote or control character. */
    public fun isInboundAddress(value: String?): Boolean =
        value != null && value.length <= MAX_INBOUND_ADDRESS_LENGTH && INBOUND_ADDRESS.matches(value)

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
