package com.eolentislabs.eolent.web.incoming

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.mail.InboundMailAddress
import com.eolentislabs.eolent.kernel.mail.InboundMailAttachment
import com.eolentislabs.eolent.kernel.mail.InboundMailHandler
import com.eolentislabs.eolent.kernel.mail.InboundMailMessage
import com.eolentislabs.eolent.kernel.mail.MailLimits
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * Maps one provider's inbound payload to the neutral inbound message (hub ADR 0035 decision 2). An adapter never logs the
 * payload; a body that is not that provider's payload is `400 Eolent.Validation`.
 */
public interface InboundMailAdapter {
    /** The JSON pointer in the body of the message's id, which is the event id in every verification mode. */
    public val eventIdPointer: String

    /** Reads [body], the whole JSON document the sender posted. */
    public fun parse(body: JsonNode): InboundMailMessage
}

private fun invalid(pointer: String): ValidationException =
    ValidationException(listOf(ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(pointer))))

private fun JsonNode.text(name: String): String? = get(name)?.takeIf { it.isString }?.asString()

/**
 * The neutral message itself, as the `data` of `{"type": "mail.received", "data": ...}` (`spec/mail.md` section 7): for a
 * relay that is not a mail provider and for the conformance suite.
 */
public class NeutralInboundMailAdapter : InboundMailAdapter {
    override val eventIdPointer: String = "/data/messageId"

    override fun parse(body: JsonNode): InboundMailMessage {
        val data = envelope(body)
        val files = data.get("attachments")?.takeIf { it.isArray } ?: throw invalid("/attachments")
        return InboundMailMessage(
            messageId = data.text("messageId").orEmpty(),
            from = address(data.get("from")) ?: InboundMailAddress(""),
            to = addresses(data.get("to")),
            subject = data.text("subject").orEmpty(),
            receivedAt = instant(data.text("receivedAt")) ?: throw invalid("/receivedAt"),
            attachments = attachments(files),
            inReplyTo = data.text("inReplyTo"),
            references = references(data.get("references")),
            cc = addresses(data.get("cc")),
            text = data.text("text"),
            html = data.text("html"),
        )
    }

    // The `data` of a `mail.received` notification.
    private fun envelope(body: JsonNode): JsonNode {
        val data = body.get("data")
        val received = body.isObject && body.text("type") == "mail.received"
        return data?.takeIf { received && it.isObject } ?: throw invalid("/type")
    }

    // Content is kept for at most MAX_ATTACHMENTS files and MAX_ATTACHMENT_BYTES together, counted on the bytes that arrive;
    // every other attachment stays as its name, type and size (ADR 0035 decision 5).
    private fun attachments(files: JsonNode): List<InboundMailAttachment> {
        var kept = 0L
        return files.toList().mapIndexed { index, file ->
            val declared = file.get("size")?.takeIf { it.isIntegralNumber }?.asLong() ?: -1
            val decoded = file.text("contentBase64")?.let { decode(it, index) }
            val keep = decoded != null && index < MailLimits.MAX_ATTACHMENTS && kept + decoded.size <= MailLimits.MAX_ATTACHMENT_BYTES
            if (keep) kept += decoded.size
            InboundMailAttachment(
                file.text("name").orEmpty(),
                file.text("contentType").orEmpty(),
                if (decoded != null) decoded.size.toLong() else declared,
                decoded?.takeIf { keep },
            )
        }
    }

    private fun decode(
        content: String,
        index: Int,
    ): ByteArray =
        try {
            Base64.getDecoder().decode(content)
        } catch (_: IllegalArgumentException) {
            throw invalid("/attachments/$index")
        }

    private fun address(node: JsonNode?): InboundMailAddress? =
        node?.takeIf { it.isObject }?.text("address")?.let { InboundMailAddress(it, node.text("name")) }

    private fun addresses(node: JsonNode?): List<InboundMailAddress> =
        if (node == null || !node.isArray) emptyList() else node.toList().map { address(it) ?: InboundMailAddress("") }

    private fun references(node: JsonNode?): List<String> {
        if (node == null || !node.isArray) return emptyList()
        // A thread id that is not a string is a malformed message (400), not an unhandled error.
        return node.mapIndexed { index, id -> if (id.isString) id.asString() else throw invalid("/references/$index") }
    }
}

/**
 * Postmark's inbound webhook (`MessageID`, `FromFull`, `ToFull`, `CcFull`, `Subject`, `Date`, `TextBody`, `HtmlBody`,
 * `Headers`, `Attachments`). Postmark cannot sign a request, so it uses [IncomingVerification.Basic] with credentials in the
 * address it is given. At most [MailLimits.MAX_ATTACHMENTS] attachments and [MailLimits.MAX_ATTACHMENT_BYTES] bytes together
 * keep their content; every other attachment stays as its name, type and size (ADR 0035 decision 5).
 */
public class PostmarkInboundMailAdapter : InboundMailAdapter {
    override val eventIdPointer: String = "/MessageID"

    override fun parse(body: JsonNode): InboundMailMessage {
        if (!body.isObject) throw invalid("/")
        val headers = headers(body.get("Headers"))
        // The provider's own id: it is also the event id (eventIdPointer), so the two never differ for one delivery.
        return InboundMailMessage(
            messageId = body.text("MessageID").orEmpty(),
            from =
                body
                    .get(
                        "FromFull",
                    )?.takeIf { it.isObject }
                    ?.let { InboundMailAddress(it.text("Email").orEmpty(), blankToNull(it.text("Name"))) }
                    ?: InboundMailAddress(""),
            to = people(body.get("ToFull")),
            subject = body.text("Subject").orEmpty(),
            receivedAt = instant(body.text("Date")) ?: throw invalid("/"),
            attachments = attachments(body.get("Attachments")),
            inReplyTo = headers["in-reply-to"]?.let { bare(it) },
            references =
                headers["references"]
                    ?.split(' ')
                    ?.filter { it.isNotBlank() }
                    ?.map { bare(it) }
                    .orEmpty(),
            cc = people(body.get("CcFull")),
            text = blankToNull(body.text("TextBody")),
            html = blankToNull(body.text("HtmlBody")),
        )
    }

    private fun attachments(list: JsonNode?): List<InboundMailAttachment> {
        if (list == null || !list.isArray) return emptyList()
        var kept = 0L
        val result = mutableListOf<InboundMailAttachment>()
        for (file in list) {
            var size = file.get("ContentLength")?.takeIf { it.isIntegralNumber }?.asLong() ?: -1
            var bytes: ByteArray? = null
            val decoded = if (result.size < MailLimits.MAX_ATTACHMENTS) file.text("Content")?.let { decode(it) } else null
            // The cap is checked against the bytes actually kept, never against the size the sender declares.
            if (decoded != null && kept + decoded.size <= MailLimits.MAX_ATTACHMENT_BYTES) {
                bytes = decoded
                kept += decoded.size
                size = decoded.size.toLong()
            }
            result += InboundMailAttachment(file.text("Name").orEmpty(), file.text("ContentType").orEmpty(), size, bytes)
        }
        return result
    }

    private fun decode(content: String): ByteArray? =
        try {
            Base64.getMimeDecoder().decode(content)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun headers(list: JsonNode?): Map<String, String> =
        if (list == null || !list.isArray) {
            emptyMap()
        } else {
            list
                .mapNotNull { h -> h.text("Name")?.let { it.lowercase() to h.text("Value").orEmpty() } }
                .groupBy({ it.first }, { it.second })
                .mapValues { it.value.first() }
        }

    private fun people(list: JsonNode?): List<InboundMailAddress> =
        if (list == null || !list.isArray) {
            emptyList()
        } else {
            list.toList().map { InboundMailAddress(it.text("Email").orEmpty(), blankToNull(it.text("Name"))) }
        }

    private fun bare(id: String): String = id.trim().trim('<', '>')

    private fun blankToNull(value: String?): String? = value?.takeIf { it.isNotEmpty() }
}

private fun instant(text: String?): Instant? =
    text?.let {
        try {
            Instant.parse(it)
        } catch (_: DateTimeException) {
            try {
                OffsetDateTime.parse(it).toInstant()
            } catch (_: DateTimeException) {
                try {
                    ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                } catch (_: DateTimeException) {
                    null
                }
            }
        }
    }

/** Builds the [IncomingWebhookEndpoint] of an inbound mail address (hub `spec/mail.md` section 7, ADR 0035). */
public object InboundMail {
    /** The body limit of an endpoint that receives mail: 40 MiB (ADR 0035 decision 5), over the helper's 256 KiB default. */
    public const val DEFAULT_MAX_BODY: Int = 40 * 1024 * 1024

    private val json = JsonMapper.builder().build()

    /**
     * An incoming-webhook endpoint [name] at [path] that reads the payload with [adapter], validates the neutral message and
     * calls every handler in [handlers], in the helper's unit of work as the `system` actor of the endpoint's tenant. The
     * event id is the message id in every verification mode ([InboundMailAdapter.eventIdPointer]), never a header, so a
     * sender that retries under a new delivery id still has one effect. [secretSetting] is the sender's secret (the Basic
     * password with [IncomingVerification.Basic]). An application with no handler accepts and discards nothing: it fails to
     * start.
     */
    @Suppress("LongParameterList") // What one endpoint is: where it is, who it serves, how the sender is checked, who handles.
    public fun endpoint(
        name: String,
        path: String,
        tenant: IncomingTenant,
        verification: IncomingVerification,
        secretSetting: String,
        adapter: InboundMailAdapter,
        handlers: List<InboundMailHandler>,
        maxBodyBytes: Int = DEFAULT_MAX_BODY,
        tolerance: Duration = Duration.ofMinutes(TOLERANCE_MINUTES),
    ): IncomingWebhookEndpoint {
        require(handlers.isNotEmpty()) { "The inbound mail endpoint \"$name\" has no handler." }
        return IncomingWebhookEndpoint(
            name = name,
            path = path,
            tenant = tenant,
            verification = verification,
            secretSetting = secretSetting,
            eventId = IncomingEventId.JsonField(adapter.eventIdPointer),
            maxBodyBytes = maxBodyBytes,
            tolerance = tolerance,
        ) { hook, outbox ->
            val message =
                try {
                    adapter.parse(json.readTree(hook.body))
                } catch (_: JacksonException) {
                    throw invalid("/")
                }
            message.validate()
            handlers.forEach { it.handle(message, outbox) }
            IncomingWebhookResponse(ACCEPTED, json.writeValueAsString(mapOf("received" to hook.eventId)))
        }
    }

    private const val ACCEPTED = 202
    private const val TOLERANCE_MINUTES = 5L
}
