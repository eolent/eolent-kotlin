package com.eolentislabs.eolent.kernel.json

import com.eolentislabs.eolent.kernel.audit.AuditRedaction
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * The value of a JSON field (hub `spec/api-conventions.md` section 4, hub ADR 0050): a JSON object of a shape that the
 * contract does not fix. Give an entity a property of this type and the data layer keeps it (`jsonb` in PostgreSQL,
 * `json` in MySQL), the API shows an object with any properties and the audit log records it without its secret members.
 * The value does not change; a new one replaces it. [check] says what is wrong with a value a caller sent: call it before
 * the value is saved.
 *
 * [text] is the value without insignificant white space, a whole number written as one and another number as a double.
 * A name that is twice in one object keeps its last value. Two values are equal when they are equal as JSON, whatever
 * the order of their members.
 */
@JsonSerialize(using = JsonFieldSerializer::class)
@JsonDeserialize(using = JsonFieldDeserializer::class)
public class JsonField private constructor(
    private val node: ObjectNode?,
) {
    /**
     * False for what is no value of a JSON field: something that is not an object, nests deeper than [MAX_DEPTH], or has
     * the character U+0000, half of a surrogate pair or a number that is no double. Only a value read from a request can
     * be so; it is never saved.
     */
    public val isAcceptable: Boolean get() = node != null

    /** The value as JSON text without insignificant white space; empty when [isAcceptable] is false. */
    public val text: String = node?.let(MAPPER::writeValueAsString).orEmpty()

    /**
     * The value as a JSON tree, a copy of its own.
     *
     * @throws IllegalStateException the value is not acceptable.
     */
    public fun value(): ObjectNode = requireNotNull(node) { NOT_ACCEPTABLE }.deepCopy()

    /**
     * The value as the audit log and events carry it: without the members whose names would make a property secret, at
     * any depth (hub `spec/audit.md` section 5). Put it into the trees of
     * [com.eolentislabs.eolent.kernel.audit.AuditChanges.between], which records it as one value.
     */
    public fun audited(): ObjectNode = AuditedObject(AuditRedaction.withoutSecrets(value()) as ObjectNode)

    /** What is wrong with the value for a field of this length, or null: `Invalid` or `TooLong` at [pointer]. */
    public fun check(
        pointer: String,
        maxLength: Int = DEFAULT_MAX_LENGTH,
    ): ValidationItem? =
        when {
            node == null -> {
                ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(pointer))
            }

            text.length > maxLength -> {
                ValidationItem(
                    PlatformErrors.Items.TOO_LONG,
                    ProblemLocation.Pointer(pointer),
                    arguments = mapOf("maxLength" to maxLength),
                )
            }

            else -> {
                null
            }
        }

    override fun equals(other: Any?): Boolean = this === other || (other is JsonField && node != null && node == other.node)

    override fun hashCode(): Int = node?.size() ?: -1

    override fun toString(): String = text

    public companion object {
        /** The largest length of a field that names none. */
        public const val DEFAULT_MAX_LENGTH: Int = 20_000

        /** The largest length a field can have. */
        public const val MAX_LENGTH: Int = 40_000

        /** How deep a value can be nested, the object itself being the first level. */
        public const val MAX_DEPTH: Int = 32

        private const val NOT_ACCEPTABLE =
            "The value is not a value of a JSON field: an object, nested at most $MAX_DEPTH deep, without the character U+0000."

        private val MAPPER: JsonMapper =
            JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()

        /**
         * The value of the JSON text [json].
         *
         * @throws IllegalArgumentException the text is not JSON, or not a value of a JSON field.
         */
        public fun parse(json: String): JsonField {
            val tree =
                try {
                    MAPPER.readTree(json)
                } catch (invalid: JacksonException) {
                    throw IllegalArgumentException(NOT_ACCEPTABLE, invalid)
                }
            return of(tree).also { require(it.isAcceptable) { NOT_ACCEPTABLE } }
        }

        /**
         * The value of a request's field, or null for none: what an endpoint and a generated module read.
         *
         * @throws ValidationException it is no value of a JSON field or longer than [maxLength], with an item at [pointer].
         */
        public fun read(
            value: Any?,
            pointer: String,
            maxLength: Int = DEFAULT_MAX_LENGTH,
        ): JsonField? {
            val field = value?.let(::of) ?: return null
            field.check(pointer, maxLength)?.let { throw ValidationException(listOf(it)) }
            return field
        }

        /**
         * The value of [value], which may not be acceptable ([isAcceptable]): a JSON tree, or what a request body holds
         * once it is read (a map, a list, a string, a number, a boolean or null).
         */
        public fun of(value: Any?): JsonField =
            when (value) {
                is JsonField -> value
                is JsonNode -> JsonField(if (value.isObject) JsonValues.node(value, 1) as ObjectNode? else null)
                is Map<*, *> -> of(MAPPER.valueToTree<JsonNode>(value))
                else -> JsonField(null)
            }
    }
}

// Marks a JSON field in the trees of a change set: it is one value there, and its secret members are already gone.
internal class AuditedObject(
    source: ObjectNode,
) : ObjectNode(
        tools.jackson.databind.node.JsonNodeFactory.instance,
        source.properties().associateTo(LinkedHashMap()) {
            it.key to it.value
        },
    )

/** Reads any JSON value, so that a value that is no object is refused by [JsonField.check] at its pointer. */
public class JsonFieldDeserializer : ValueDeserializer<JsonField>() {
    override fun deserialize(
        parser: JsonParser,
        context: DeserializationContext,
    ): JsonField = JsonField.of(context.readTree(parser))
}

/** Writes the value as it is; a value that is not acceptable is written as null. */
public class JsonFieldSerializer : ValueSerializer<JsonField>() {
    override fun serialize(
        value: JsonField,
        generator: JsonGenerator,
        context: SerializationContext,
    ) {
        if (value.isAcceptable) generator.writeTree(value.value()) else generator.writeNull()
    }
}
