package com.eolentislabs.eolent.kernel.events

import com.eolentislabs.eolent.kernel.audit.AuditRedaction
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.kernel.json.KotlinIsPropertyNames
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.manifest.ManifestEntity
import com.eolentislabs.eolent.kernel.manifest.ManifestEvent
import com.eolentislabs.eolent.kernel.manifest.ManifestTenancy
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.URISyntaxException
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Settings of the event envelope. */
public data class EventOptions(
    /**
     * Resolves a relative `dataSchema` of a manifest event into the absolute URI the envelope carries (hub
     * `spec/events.md` section 2). Required when any module declares a relative `dataSchema` on a published event. Its
     * path ends with `/`, so resolving keeps its last segment (`https://x.example/eolent/`, not `https://x.example/eolent`).
     */
    val schemaBaseUri: URI? = null,
)

/** An event that would not conform to hub `spec/events.md`; the message says why. A mistake in the calling code. */
public class InvalidEventException(
    message: String,
) : IllegalStateException(message)

// A JSON field in the data of an event goes without its secret members; a secret anywhere else still refuses the event.
@JsonSerialize(using = JsonFieldWithoutSecrets::class)
private abstract class JsonFieldInEvents

internal class JsonFieldWithoutSecrets : ValueSerializer<JsonField>() {
    override fun serialize(
        value: JsonField,
        generator: JsonGenerator,
        context: SerializationContext,
    ) {
        if (value.isAcceptable) generator.writeTree(value.audited()) else generator.writeNull()
    }
}

/**
 * Creates envelopes that conform to hub `spec/events.md`: the type is an event an installed module declares as
 * published, the source is that module, `tenantid` follows the tenancy of the event's entity, the actor rules hold, and
 * the data is a JSON object without a property the audit log redacts.
 */
public class EventEnvelopeFactory(
    modules: ModuleSet,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val options: EventOptions = EventOptions(),
    private val context: EventContextAccessor = EventContextAccessor.AMBIENT,
    private val trace: TraceContextSource = TraceContextSource.NONE,
    /**
     * Turns data that is not a JSON tree into one; the application passes its own, which knows its types. The factory adds
     * [KotlinIsPropertyNames] to it: the check for sensitive properties needs the names the entity has.
     */
    mapper: JsonMapper = JsonMapper.builder().build(),
) {
    private val mapper: JsonMapper =
        mapper
            .rebuild()
            .addModule(KotlinIsPropertyNames.module())
            .addMixIn(JsonField::class.java, JsonFieldInEvents::class.java)
            .build()

    private class Publisher(
        val manifest: ModuleManifest,
        val event: ManifestEvent,
        val entity: ManifestEntity?,
    )

    // The module set has checked that no two modules publish the same event.
    private val publishers: Map<String, Publisher> =
        modules.manifests
            .flatMap { manifest ->
                manifest.events
                    .filter { it.direction == ManifestEvent.Direction.PUBLISHES }
                    .map { event -> Publisher(manifest, event, manifest.entities.find { it.name == event.entity }) }
            }.associateBy { it.event.name }

    init {
        val problems = problems(modules, options)
        require(problems.isEmpty()) { problems.joinToString("\n") }
    }

    /**
     * Throws [InvalidEventException] when no installed module declares [type] as a published event: for code that
     * records an event now and creates it later.
     */
    public fun requirePublished(type: String) {
        if (type !in publishers) invalid(type, NOT_DECLARED)
    }

    /** The context events are stamped with right now. */
    public fun currentContext(): EventContext = context.current()

    /** The trace context events are stamped with right now: the current one, or a new trace. */
    public fun currentTrace(): TraceContext = trace.current() ?: TraceContext.newTrace()

    /**
     * Creates the envelope of the event [type] with [data]: a JSON object, or a value that [mapper] turns into one.
     *
     * [id] is chosen by the caller when the event must have a known id (an audit entry carries the id of its event).
     * [eventContext] and [eventTrace] replace the current ones for an event about something other than the current
     * request, for example one recorded earlier and built now.
     *
     * @throws InvalidEventException the event would not conform to the specification.
     */
    public fun create(
        type: String,
        data: Any,
        subject: String? = null,
        id: UUID? = null,
        eventContext: EventContext? = null,
        eventTrace: TraceContext? = null,
    ): EventEnvelope {
        val publisher =
            publishers[type]
                ?: invalid(type, NOT_DECLARED)
        val tree = data as? JsonNode ?: mapper.valueToTree(data)
        if (tree !is ObjectNode) invalid(type, "data must be a JSON object, not ${tree.nodeType}")
        findSecret(tree, publisher.entity?.sensitiveProperties.orEmpty())?.let {
            invalid(
                type,
                "data contains the property \"$it\", which the audit log redacts and events must not carry (spec/events.md section 4)",
            )
        }
        val stamped = eventContext ?: context.current()
        // An entity the manifest does not declare is treated as tenant-scoped, so a mistake never drops tenantid from tenant data.
        val tenantScoped = publisher.entity?.tenancy != ManifestTenancy.NONE
        if (tenantScoped && stamped.tenantId == null) {
            invalid(type, "it is about tenant-scoped data but no tenant is established; events never guess a tenant")
        }
        return EventEnvelope(
            id = id ?: LoadScope.ordinaryIds(ids::next),
            source = EventEnvelope.SOURCE_PREFIX + publisher.manifest.name,
            type = type,
            // Microseconds: what both databases keep (DATETIME(6), timestamptz), so a stored event reads back equal.
            time = clock.instant().truncatedTo(ChronoUnit.MICROS),
            data = tree.deepCopy(),
            context = if (tenantScoped) stamped else stamped.copy(tenantId = null),
            trace = eventTrace ?: currentTrace(),
            subject = subject,
            dataSchema = publisher.event.dataSchema?.let { resolve(it, options) },
        )
    }

    public companion object {
        private const val NOT_DECLARED = "no installed module declares it as a published event (spec/events.md section 1)"

        /**
         * The problems that make envelopes of [modules] impossible to create with [options]: a `dataSchema` that is not a
         * URI, or a relative one with no base URI to resolve it against. Empty when there are none.
         */
        public fun problems(
            modules: ModuleSet,
            options: EventOptions,
        ): List<String> {
            val problems = mutableListOf<String>()
            if (options.schemaBaseUri != null && !options.schemaBaseUri.isAbsolute) {
                problems += "the schema base URI \"${options.schemaBaseUri}\" is not absolute"
            }
            if (options.schemaBaseUri != null &&
                !options.schemaBaseUri.path
                    .orEmpty()
                    .endsWith("/")
            ) {
                problems += "the schema base URI \"${options.schemaBaseUri}\" does not end with /, so resolving would drop its last segment"
            }
            for (manifest in modules.manifests) {
                for (event in manifest.events.filter { it.direction == ManifestEvent.Direction.PUBLISHES }) {
                    val schema = event.dataSchema ?: continue
                    val uri = parse(schema)
                    when {
                        uri == null -> {
                            problems +=
                                "event \"${event.name}\" of module \"${manifest.name}\" has the dataSchema \"$schema\", which is not a URI"
                        }

                        !uri.isAbsolute && options.schemaBaseUri == null -> {
                            problems += "event \"${event.name}\" of module \"${manifest.name}\" has the relative dataSchema \"$schema\"; " +
                                "configure a schema base URI (spec/events.md section 2)"
                        }
                    }
                }
            }
            return problems
        }

        private fun parse(text: String): URI? =
            try {
                URI(text)
            } catch (_: URISyntaxException) {
                null
            }

        // problems() has made sure that the schema parses and, when relative, has a base.
        private fun resolve(
            schema: String,
            options: EventOptions,
        ): URI {
            val uri = URI(schema)
            return if (uri.isAbsolute) uri else requireNotNull(options.schemaBaseUri).resolve(uri)
        }

        private fun invalid(
            type: String,
            reason: String,
        ): Nothing = throw InvalidEventException("Event \"$type\": $reason.")

        private fun findSecret(
            node: JsonNode,
            sensitive: List<String>,
        ): String? =
            when {
                node.isObject -> {
                    node.properties().firstNotNullOfOrNull { (name, value) ->
                        name.takeIf { AuditRedaction.isSpecSecret(it, sensitive) } ?: findSecret(value, sensitive)
                    }
                }

                node.isArray -> {
                    node.values().firstNotNullOfOrNull { findSecret(it, sensitive) }
                }

                else -> {
                    null
                }
            }
    }
}
