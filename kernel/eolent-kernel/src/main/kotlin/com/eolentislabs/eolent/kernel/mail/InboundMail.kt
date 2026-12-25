package com.eolentislabs.eolent.kernel.mail

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.outbox.Outbox
import java.time.Instant

/** A person on an inbound message: a plain `local@domain` [address] and an optional display [name]. */
public data class InboundMailAddress(
    val address: String,
    val name: String? = null,
)

/**
 * An attachment of an inbound message. Its [name], [contentType] and [size] are always known; the bytes are `null` when
 * they were not kept (ADR 0035 decision 5: an attachment above the limits of ADR 0032 stays as its name, type and size).
 */
public class InboundMailAttachment(
    public val name: String,
    public val contentType: String,
    public val size: Long,
    content: ByteArray? = null,
) {
    private val bytes: ByteArray? = content?.copyOf()

    /** A copy of the bytes, or `null` when they were not kept. */
    public val content: ByteArray? get() = bytes?.copyOf()

    override fun equals(other: Any?): Boolean =
        other is InboundMailAttachment &&
            name == other.name &&
            contentType == other.contentType &&
            size == other.size &&
            bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * (31 * (31 * name.hashCode() + contentType.hashCode()) + size.hashCode()) + bytes.contentHashCode()

    // Never the name, type, size or content (ADR 0035 rule 1).
    override fun toString(): String = "InboundMailAttachment"
}

/**
 * The neutral inbound message (hub `spec/mail.md` section 7, ADR 0035): what every provider adapter produces and every
 * handler receives. [messageId] is the message's own id; the incoming-webhook helper claims it as the event id. Nothing
 * of it is ever logged: [toString] names nothing.
 */
public data class InboundMailMessage(
    val messageId: String,
    val from: InboundMailAddress,
    val to: List<InboundMailAddress>,
    val subject: String,
    val receivedAt: Instant,
    val attachments: List<InboundMailAttachment> = emptyList(),
    val inReplyTo: String? = null,
    val references: List<String> = emptyList(),
    val cc: List<InboundMailAddress> = emptyList(),
    val text: String? = null,
    val html: String? = null,
) {
    /** Throws `400 Eolent.Validation` (one item per violation) when this is not a valid neutral inbound message. */
    public fun validate() {
        val items = mutableListOf<ValidationItem>()
        if (messageId.isBlank()) items += ValidationItem(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/messageId"))
        if (!MailLimits.isInboundAddress(from.address)) items += invalid("/from")
        if (to.isEmpty() || to.any { !MailLimits.isInboundAddress(it.address) }) items += invalid("/to")
        if (cc.any { !MailLimits.isInboundAddress(it.address) }) items += invalid("/cc")
        attachments.forEachIndexed { index, file ->
            if (file.name.isEmpty() || file.contentType.isEmpty() || file.size < 0) items += invalid("/attachments/$index")
        }
        if (items.isNotEmpty()) throw ValidationException(items)
    }

    private fun invalid(pointer: String) = ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(pointer))

    override fun toString(): String = "InboundMailMessage"
}

/**
 * A module's handler for the tenant's inbound mail (ADR 0035 decision 2). It runs for each verified message that is new,
 * as the `system` actor in the endpoint's tenant, inside the incoming-webhook helper's unit of work, so what it changes and
 * the claim of the message id commit together; a failure rolls both back and the sender retries. It never sees a
 * provider's format.
 */
public fun interface InboundMailHandler {
    /** Handles [message]; stage changes and events through [outbox]. */
    public fun handle(
        message: InboundMailMessage,
        outbox: Outbox,
    )
}
