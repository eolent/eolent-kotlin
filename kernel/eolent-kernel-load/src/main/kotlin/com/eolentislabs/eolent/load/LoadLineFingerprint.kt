package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.json.JsonField
import org.hibernate.metamodel.mapping.AttributeMapping
import org.hibernate.metamodel.mapping.EmbeddableValuedModelPart
import org.hibernate.metamodel.mapping.PluralAttributeMapping
import org.hibernate.metamodel.mapping.internal.ToOneAttributeMapping
import org.hibernate.persister.entity.EntityPersister
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.HexFormat

/**
 * What the load map holds of a line in place of a version, which a line has not (hub `spec/load.md` section 5.5): the
 * SHA-256, in hexadecimal, of the values of the row as the database gives them back. The same stored row gives the same
 * text: a decimal is written without its trailing zeros, a moment to the microsecond, and the members of a JSON value by
 * their names, whose order a database may not keep.
 */
internal object LoadLineFingerprint {
    private const val TENANT = "tenantId"

    /** Of [row], read from the database in a session of its own. */
    fun of(
        persister: EntityPersister,
        row: Any,
        identifierOf: (Any) -> Any?,
    ): String {
        val text = StringBuilder()
        val attributes = persister.attributeMappings
        val values = persister.getValues(row)
        (0 until attributes.size())
            .map { attributes.get(it) to values[it] }
            .filter { it.first.attributeName != TENANT }
            .sortedBy { it.first.attributeName }
            .forEach { (attribute, value) -> add(text, attribute, value, attribute.attributeName, identifierOf) }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toString().toByteArray()))
    }

    private fun add(
        text: StringBuilder,
        attribute: AttributeMapping,
        value: Any?,
        path: String,
        identifierOf: (Any) -> Any?,
    ) {
        when {
            attribute is PluralAttributeMapping -> {
                return
            }

            attribute is EmbeddableValuedModelPart -> {
                val embeddable = attribute.embeddableTypeDescriptor
                val values = value?.let(embeddable::getValues)
                for (i in 0 until embeddable.attributeMappings.size()) {
                    val inner = embeddable.attributeMappings.get(i)
                    add(text, inner, values?.get(i), "$path/${inner.attributeName}", identifierOf)
                }
            }

            else -> {
                val written = value?.let { written(if (attribute is ToOneAttributeMapping) identifierOf(it) else it) }
                // The length keeps one value from reading as two.
                text.append(path).append('=')
                if (written != null) text.append(written.length).append(':').append(written)
                text.append(';')
            }
        }
    }

    private fun written(value: Any?): String =
        when (value) {
            is BigDecimal -> if (value.signum() == 0) "0" else value.stripTrailingZeros().toPlainString()
            is Instant -> value.truncatedTo(ChronoUnit.MICROS).toString()
            is OffsetDateTime -> written(value.withOffsetSameInstant(ZoneOffset.UTC).toInstant())
            is ByteArray -> HexFormat.of().formatHex(value)
            is JsonField -> if (value.isAcceptable) canonical(value.value()) else ""
            else -> value.toString()
        }

    private fun canonical(node: JsonNode): String =
        when {
            node.isObject -> {
                node
                    .properties()
                    .sortedBy { it.key }
                    .joinToString(",", "{", "}") { "${it.key.length}:${it.key}:${canonical(it.value)}" }
            }

            node.isArray -> {
                node.values().joinToString(",", "[", "]", transform = ::canonical)
            }

            node.isNumber -> {
                written(node.decimalValue())
            }

            else -> {
                node.toString()
            }
        }
}
