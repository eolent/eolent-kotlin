package com.eolentislabs.eolent.kafka

import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.jobs.contracts.JobEntries
import com.eolentislabs.eolent.kernel.events.ActorType
import com.eolentislabs.eolent.kernel.events.EventContext
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.SystemComponent
import com.eolentislabs.eolent.kernel.events.TraceContext
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.jobs.JobContext
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.security.MessageDigest
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.util.UUID

internal const val HANDLE_JOB = "Kafka.Messages.Handle"

internal const val COMPONENT_PREFIX = "kafka:"

// A message with a repeated name or text after its object is not read.
private val MAPPER =
    JsonMapper
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

internal sealed interface Intake {
    data object Accepted : Intake

    data object Repeated : Intake

    /** [reason] never quotes the content of the message. */
    data class Refused(
        val reason: String,
    ) : Intake
}

private fun ObjectNode.text(name: String): String? = get(name)?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotEmpty() }

internal fun isUniqueViolation(failure: Throwable): Boolean = failure is UniqueViolationException || UniqueViolations.read(failure) != null

/**
 * The rules of `spec/kafka.md` section 3 for one message: refused with a reason, a repeat, or stored as an entry of
 * `Kafka.Messages.Handle` with its claim, in one commit.
 */
@Suppress("LongParameterList")
internal class KafkaIntake(
    private val properties: KafkaProperties,
    private val publishedTypes: Set<String>,
    /** Whether the tenant exists and is not suspended. */
    private val active: (UUID) -> Boolean,
    private val store: JdbcKafkaStore,
    private val unitOfWork: UnitOfWork,
    private val entries: JobEntries,
    private val ids: IdGenerator,
    private val clock: Clock,
) {
    fun accept(
        topic: KafkaTopicIn,
        value: ByteArray?,
    ): Intake =
        when {
            value == null || value.isEmpty() -> Intake.Refused("it is empty")
            value.size > properties.maxMessageBytes -> Intake.Refused("it is larger than the limit")
            else -> read(value)?.let { accept(topic, it) } ?: Intake.Refused("it is not a JSON object")
        }

    private fun accept(
        topic: KafkaTopicIn,
        message: ObjectNode,
    ): Intake {
        val id = message.text("id")
        val source = message.text("source")
        val type = message.text("type")
        val complete = message.text("specversion") == "1.0" && id != null
        if (!complete || source == null || type == null) return Intake.Refused("it lacks specversion 1.0, id, source or type")
        refusal(message, source, type)?.let { return Intake.Refused(it) }
        val named = message.get("tenantid")?.takeUnless { it.isNull }
        val claimed = named?.let { uuid(message.text("tenantid")) ?: return Intake.Refused("its tenantid is not a tenant's id") }
        val tenantId = topic.tenant ?: claimed
        tenantRefusal(topic, tenantId, claimed)?.let { return Intake.Refused(it) }
        val tenant = checkNotNull(tenantId)
        message.put("tenantid", tenant.toString())
        val component = SystemComponent(COMPONENT_PREFIX + topic.name)
        return TenantContext.inTenant(tenant) {
            SystemComponent.run(component) { keep(topic.name, tenant, hash(source, id), message.toString()) }
        }
    }

    private fun tenantRefusal(
        topic: KafkaTopicIn,
        tenantId: UUID?,
        claimed: UUID?,
    ): String? =
        when {
            tenantId == null -> "it has no tenantid on a trusted topic"
            claimed != null && claimed != tenantId -> "it names another tenant than the topic's"
            topic.trusted && !active(tenantId) -> "its tenant does not exist or is suspended"
            else -> null
        }

    private fun refusal(
        message: ObjectNode,
        source: String,
        type: String,
    ): String? {
        val data = message.get("data")
        return when {
            // What the application says about itself cannot be said from outside.
            EventEnvelope.isReservedSource(source) -> "its source is the application's own"

            type in publishedTypes -> "its type is one the application publishes"

            // A binary payload has no place in an event of the application; without it the message would be taken as empty.
            message.get("data_base64")?.isNull == false -> "it carries data_base64"

            data != null && !data.isNull && !data.isObject -> "its data is not a JSON object"

            else -> null
        }
    }

    @Suppress("TooGenericExceptionCaught") // A unique violation comes in more than one type; anything else is thrown on.
    private fun keep(
        topic: String,
        tenantId: UUID,
        hash: String,
        json: String,
    ): Intake =
        try {
            unitOfWork.run { store(topic, tenantId, hash, json) }
        } catch (failure: RuntimeException) {
            if (!isUniqueViolation(failure)) throw failure
            Intake.Repeated
        }

    private fun store(
        topic: String,
        tenantId: UUID,
        hash: String,
        json: String,
    ): Intake {
        val now = clock.instant()
        val claimed = store.claimedAt(tenantId, topic, hash)
        if (claimed != null && claimed > now - properties.deduplicationWindow) return Intake.Repeated
        // A failed message of the same id that is older than the window makes way for the new one; a waiting one is left to run.
        if (store.failed(tenantId, true, topic, hash) == false) return Intake.Repeated
        if (claimed == null) {
            store.insertClaim(tenantId, topic, hash, now)
        } else if (!store.renewClaim(tenantId, topic, hash, claimed, now)) {
            return Intake.Repeated
        }
        store.delete(tenantId, true, topic, hash)
        val row = KafkaMessageRow(ids.next(), tenantId, true, topic, hash, json, now)
        store.insert(row)
        entries.add(HANDLE_JOB, row.id.toString())
        return Intake.Accepted
    }

    private fun read(value: ByteArray): ObjectNode? =
        try {
            MAPPER.readTree(value) as? ObjectNode
        } catch (_: JacksonException) {
            null
        }

    // source and id together identify a message; the length keeps two pairs apart.
    private fun hash(
        source: String,
        id: String,
    ): String = MessageDigest.getInstance("SHA-256").digest("${source.length}:$source$id".toByteArray()).toHexString()
}

private fun uuid(text: String?): UUID? =
    text?.takeIf { it.length == UUID_LENGTH }?.let {
        try {
            UUID.fromString(it)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

private const val UUID_LENGTH = 36

/**
 * The envelope the subscribers get: the actor is the system, whatever the message says; an id that is no UUID becomes one
 * derived from source and id, so a repeat has the same.
 */
internal fun envelopeOf(row: KafkaMessageRow): EventEnvelope {
    val message = MAPPER.readTree(row.json) as ObjectNode
    val source = checkNotNull(message.text("source"))
    check(!EventEnvelope.isReservedSource(source)) { "A message from outside never has a source of the application." }
    val trace =
        message.text("traceparent")?.let { traceOf(it, message.text("tracestate")) } ?: TraceContext.newTrace()
    return EventEnvelope(
        id = uuid(message.text("id")) ?: UUID.nameUUIDFromBytes(row.messageKey.toByteArray()),
        source = source,
        type = checkNotNull(message.text("type")),
        time = message.text("time")?.let(::instant) ?: row.createdAt,
        data = message.get("data") as? ObjectNode ?: MAPPER.createObjectNode(),
        context = EventContext(row.tenantId, ActorType.SYSTEM),
        trace = trace,
        subject = message.text("subject"),
        dataSchema = message.text("dataschema")?.let(::absolute),
    )
}

private fun traceOf(
    parent: String,
    state: String?,
): TraceContext? =
    try {
        TraceContext(parent, state)
    } catch (_: IllegalArgumentException) {
        null
    }

private fun instant(text: String): Instant? =
    try {
        Instant.parse(text)
    } catch (_: DateTimeException) {
        null
    }

private fun absolute(text: String): URI? = runCatching { URI.create(text) }.getOrNull()?.takeIf { it.isAbsolute }

/**
 * Hands the stored message of an entry of `Kafka.Messages.Handle` to the subscribers that name its type. A sink of every
 * type (webhooks, this module) passes on what the application says, and a message from outside is not that.
 */
internal fun handleStored(subscribers: () -> List<EventSubscriber>): (KafkaMessageRow, JobContext) -> Unit =
    { row, context ->
        val envelope = envelopeOf(row)
        val component = SystemComponent(COMPONENT_PREFIX + row.topic, mapOf("x-jobRun" to context.runId.toString()))
        for (subscriber in subscribers().filter { envelope.type in it.eventTypes }) {
            SystemComponent.run(component) { subscriber.handle(envelope) }
        }
    }
