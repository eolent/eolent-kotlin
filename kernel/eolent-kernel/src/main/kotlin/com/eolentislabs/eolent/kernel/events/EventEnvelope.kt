package com.eolentislabs.eolent.kernel.events

import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.time.DateTimeException
import java.time.Instant
import java.util.UUID

/**
 * An Eolent event: the CloudEvents 1.0 profile of hub `spec/events.md`. Create it with [EventEnvelopeFactory], which
 * checks it against the manifests; this class holds the rules that need no manifest. [data] is a copy the envelope
 * owns; do not change it.
 */
public data class EventEnvelope(
    /** Unique per event; a redelivery carries the same id. */
    val id: UUID,
    /**
     * `urn:eolent:module:` and the manifest name of the publishing module; for a message that came from outside (hub
     * `spec/kafka.md` section 3) the source it named, which is never an `urn:eolent:` one.
     */
    val source: String,
    /** The event name declared in the publisher's manifest, for example `identity.user.created`. */
    val type: String,
    /** When the change was committed, or when the action happened for an event with no change. */
    val time: Instant,
    val data: ObjectNode,
    val context: EventContext,
    val trace: TraceContext,
    /** The identifier of the entity the event is about, when there is one. */
    val subject: String? = null,
    /** The absolute URI of the schema of [data], when the manifest declares one. */
    val dataSchema: URI? = null,
) {
    init {
        require(isModule(source) || (source.isNotEmpty() && !isReservedSource(source))) {
            "The source \"$source\" does not name a module ($SOURCE_PREFIX<module>)."
        }
        require(type.isNotEmpty()) { "An event has a type." }
        require(dataSchema == null || dataSchema.isAbsolute) { "The dataschema \"$dataSchema\" is not an absolute URI." }
    }

    /** The manifest name of the publishing module; empty for a message that came from outside. */
    val module: String get() = if (isModule(source)) source.removePrefix(SOURCE_PREFIX) else ""

    /** The CloudEvents JSON structured mode (`application/cloudevents+json`) of the event (hub `spec/events.md` section 6). */
    public fun toJson(): String = MAPPER.writeValueAsString(toNode())

    private fun toNode(): ObjectNode {
        val node = MAPPER.createObjectNode()
        node.put("specversion", SPEC_VERSION)
        node.put("id", id.toString())
        node.put("source", source)
        node.put("type", type)
        node.put("time", time.toString())
        node.put("datacontenttype", DATA_CONTENT_TYPE)
        dataSchema?.let { node.put("dataschema", it.toString()) }
        subject?.let { node.put("subject", it) }
        context.tenantId?.let { node.put("tenantid", it.toString()) }
        node.put("traceparent", trace.traceparent)
        trace.tracestate?.let { node.put("tracestate", it) }
        node.put("actortype", context.actorType.wireName)
        context.actorId?.let { node.put("actorid", it.toString()) }
        context.onBehalfOf?.let { node.put("onbehalfof", it.toString()) }
        node.set("data", data.deepCopy())
        return node
    }

    public companion object {
        public const val SOURCE_PREFIX: String = "urn:eolent:module:"
        public const val SPEC_VERSION: String = "1.0"
        public const val DATA_CONTENT_TYPE: String = "application/json"

        // Sources under this name are the application's own: only a module's is one.
        private const val RESERVED = "urn:eolent:"

        private val ENCODED = Regex("%([0-9a-fA-F]{2})")

        /**
         * Whether [source] is under `urn:eolent:`, the application's own name, in any letter case and also once
         * percent-encoded characters are decoded: what a message from outside may never say.
         */
        public fun isReservedSource(source: String): Boolean =
            ENCODED
                .replace(source) {
                    it.groupValues[1]
                        .toInt(HEX)
                        .toChar()
                        .toString()
                }.startsWith(RESERVED, ignoreCase = true)

        private const val HEX = 16

        private fun isModule(source: String): Boolean = source.startsWith(SOURCE_PREFIX) && source.length > SOURCE_PREFIX.length

        /** The media type of [toJson]. */
        public const val MEDIA_TYPE: String = "application/cloudevents+json"

        private val MAPPER: JsonMapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()

        /**
         * Reads an event in the JSON structured mode. Attributes this profile does not define, a module's own extension
         * attributes among them, are ignored, as consumers must.
         *
         * @throws EventFormatException the text is not an Eolent event.
         */
        public fun fromJson(json: String): EventEnvelope =
            try {
                read(MAPPER.readTree(json))
            } catch (exception: JacksonException) {
                throw EventFormatException("not JSON: ${exception.originalMessage}", exception)
            } catch (exception: IllegalArgumentException) {
                throw EventFormatException(exception.message ?: "a value is not valid", exception)
            } catch (exception: DateTimeException) {
                throw EventFormatException("\"time\" is not an RFC 3339 timestamp", exception)
            }

        private fun read(root: JsonNode): EventEnvelope {
            require(root.isObject) { "an event is a JSON object" }

            fun optional(name: String): String? =
                root.get(name)?.let { value ->
                    require(value.isString) { "\"$name\" is not a string" }
                    value.stringValue()
                }

            fun required(name: String): String = requireNotNull(optional(name)) { "\"$name\" is missing" }
            require(required("specversion") == SPEC_VERSION) { "\"specversion\" is not $SPEC_VERSION" }
            require(required("datacontenttype") == DATA_CONTENT_TYPE) { "\"datacontenttype\" is not $DATA_CONTENT_TYPE" }
            val source = required("source")
            require(isModule(source)) { "The source \"$source\" does not name a module ($SOURCE_PREFIX<module>)." }
            val data = root.get("data")
            require(data is ObjectNode) { "\"data\" is not a JSON object" }
            val actorType = required("actortype")
            return EventEnvelope(
                id = UUID.fromString(required("id")),
                source = source,
                type = required("type"),
                time = Instant.parse(required("time")),
                data = data,
                context =
                    EventContext(
                        tenantId = optional("tenantid")?.let(UUID::fromString),
                        actorType = requireNotNull(ActorType.fromWireName(actorType)) { "\"actortype\" \"$actorType\" is not one" },
                        actorId = optional("actorid")?.let(UUID::fromString),
                        onBehalfOf = optional("onbehalfof")?.let(UUID::fromString),
                    ),
                trace = TraceContext(required("traceparent"), optional("tracestate")),
                subject = optional("subject"),
                dataSchema = optional("dataschema")?.let(URI::create),
            )
        }
    }
}

/** The text read by [EventEnvelope.fromJson] is not an Eolent event. */
public class EventFormatException(
    reason: String,
    cause: Throwable? = null,
) : RuntimeException("The text is not an Eolent event: $reason", cause)
