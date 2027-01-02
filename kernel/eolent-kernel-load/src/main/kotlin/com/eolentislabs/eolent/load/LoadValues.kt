package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.kernel.loading.LoadRowException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import kotlin.reflect.KClass

/** What a text must be to be kept as it is. */
internal object Text {
    fun isStorable(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\u0000' || c.isLowSurrogate()) return false
            if (c.isHighSurrogate()) {
                if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return false
                i++
            }
            i++
        }
        return true
    }

    // The white space of the specification's other implementation: the Unicode spaces, the no-break ones included.
    fun isSpace(c: Char): Boolean =
        c in '\t'..'\r' || c == '\u0085' || c.category == CharCategory.SPACE_SEPARATOR ||
            c.category == CharCategory.LINE_SEPARATOR || c.category == CharCategory.PARAGRAPH_SEPARATOR

    fun trim(text: String): String = text.trim(::isSpace)
}

/** One old row, transformed: what is written, what it refers to and the hash of both. */
internal class PreparedRow {
    var legacyId: String? = null
    var fullKey: String? = null
    var legacyKey: String? = null
    var hash: String = ""
    val values = LinkedHashMap<String, Any?>()

    /** The legacy identifier each reference field points to; the new id is looked up in the map. */
    val references = mutableListOf<Pair<PlanField, String>>()
    var rejection: LoadRowException? = null

    /** The code by which the writer left the row out. */
    var leftOut: String? = null

    /** The reference fields that were resolved through a tombstone, to what an erasure left behind. */
    val erased = mutableSetOf<String>()

    /** Marks that the values alone give, a value that was put in: code and field. */
    val marks = mutableListOf<Pair<String, String>>()

    /** The values that a rule changed: field, rule and difference. */
    val changes = mutableListOf<Triple<String, String, BigDecimal>>()

    /** Old users of this row that have no user here. */
    val unmatchedUsers = mutableListOf<String>()
    var inexactTime = false

    /** Whether a field of `later` waits for the second pass. */
    var pending = false

    /** Every mark of the record that was written for this row, set in the transaction of its write. */
    var written: List<Pair<String, String>> = emptyList()
}

/** The rules of section 3 of hub `spec/load.md` and the values of section 12.1. */
@Suppress("TooManyFunctions")
internal object LoadValues {
    private val NUMBER = Regex("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)")
    private val MOMENT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
    private const val TICK = 100
    private const val TICKS = 7
    private val UUID_DIGITS = Regex("[0-9a-fA-F]{32}")
    private const val UUID_DIGITS_OF_HALF = 16
    private const val HEX = 16

    private val WHOLE: Set<KClass<*>> = setOf(Byte::class, Short::class, Int::class, Long::class, BigInteger::class)
    private val DECIMAL: Set<KClass<*>> = setOf(BigDecimal::class, Double::class, Float::class)
    private val OTHER: Set<KClass<*>> =
        setOf(
            String::class,
            Boolean::class,
            UUID::class,
            LocalDate::class,
            Instant::class,
            OffsetDateTime::class,
            ByteArray::class,
            JsonField::class,
        )

    fun isSupported(type: KClass<*>): Boolean = type in WHOLE || type in DECIMAL || type in OTHER || type.java.isEnum

    fun isDecimal(type: KClass<*>): Boolean = type in DECIMAL

    fun keeps(
        entry: PlanEntry,
        row: List<Any?>,
    ): Boolean = holds(entry.mapping.where) { row[entry.columns.getValue(it)] }

    fun holds(
        conditions: List<MappingCondition>,
        read: (String) -> Any?,
    ): Boolean =
        conditions.all { condition ->
            val value = read(condition.column)
            when {
                condition.empty != null -> {
                    condition.empty == (value == null || value == "")
                }

                value == null || value == LoadBadValue || value is JsonField -> {
                    false
                }

                else -> {
                    val text = text(value, null)
                    (condition.among ?: listOfNotNull(condition.equalTo)).any { text(it, null) == text }
                }
            }
        }

    /** The key of a row as text, or null when a value of it is empty. */
    fun key(values: List<Any?>): List<String>? {
        val texts = ArrayList<String>(values.size)
        for (value in values) {
            if (value == null || value == "") return null
            if (value == LoadBadValue || value is JsonField) throw LoadRowException(Codes.INVALID)
            val text =
                plainText(value)
                    ?: throw LoadRefusedException("A key column holds a ${value.javaClass.simpleName}, which cannot be a key.")
            checked(text, null)
            texts += text
        }
        return texts
    }

    fun prepare(
        plan: LoadPlan,
        source: String,
        entry: PlanEntry,
        row: List<Any?>,
        users: Map<String, UUID?> = emptyMap(),
    ): PreparedRow {
        val prepared = PreparedRow()
        try {
            val key = key(row.take(entry.read.keyLength)) ?: throw LoadRowException(Codes.REQUIRED)
            val id = LegacyIds.of(source, entry.mapping.name, key)
            prepared.legacyId = id.value
            prepared.fullKey = id.fullKey
            prepared.legacyKey = LegacyIds.sha256(id.value)
            val hashed = StringBuilder("1\n")
            for (field in entry.fields) {
                val canonical =
                    if (field.target != null) {
                        reference(source, entry, field.target, field, row)
                            .also { if (it == null) prepared.values[field.name] = null else prepared.references += field to it }
                    } else {
                        val converted = convert(plan, entry, field, row, prepared, users)
                        prepared.values[field.name] = converted?.first
                        converted?.second
                    }
                // Empty fields are left out, so a field added to the mapping that is empty changes no hash.
                if (canonical != null) hashed.append("${field.name.length}:${field.name}${canonical.length}:$canonical")
            }
            for (name in entry.empty) prepared.values[name] = null
            prepared.hash = LegacyIds.sha256(hashed.toString())
        } catch (rejection: LoadRowException) {
            prepared.rejection = rejection
        }
        return prepared
    }

    private fun reference(
        source: String,
        entry: PlanEntry,
        target: PlanEntry,
        field: PlanField,
        row: List<Any?>,
    ): String? {
        val values = field.columns.map { row[entry.columns.getValue(it)] }
        if (values.all { it == null || it == "" }) return null
        val key = key(values) ?: throw LoadRowException(Codes.INVALID, field.name)
        return LegacyIds.of(source, target.mapping.name, key).value
    }

    /** The value of a field as the request takes it, and its canonical text for the hash; null for no value. */
    fun convert(
        plan: LoadPlan,
        entry: PlanEntry,
        field: PlanField,
        row: List<Any?>,
        prepared: PreparedRow,
        users: Map<String, UUID?>,
    ): Pair<Any, String>? {
        if (field.rule.user != null) return user(plan, entry, field, row, prepared, users)
        var value = raw(entry, field, row)
        if (value is String) {
            checked(value, field.name)
            val trimmed = Text.trim(value)
            val held = if (trimmed.isEmpty() && !field.rule.keepEmpty) null else trimmed
            if (trimmed.length != value.length) {
                prepared.changes += Triple(field.name, if (held == null) "blank" else "trimmed", BigDecimal.ZERO)
            }
            value = held
        }
        if (value == null && field.rule.default != null) {
            value = field.rule.default
            prepared.marks += "defaulted" to field.name
        }
        return value?.let { typed(plan, field, it, prepared) }
    }

    private fun user(
        plan: LoadPlan,
        entry: PlanEntry,
        field: PlanField,
        row: List<Any?>,
        prepared: PreparedRow,
        users: Map<String, UUID?>,
    ): Pair<Any, String>? {
        val old = row[entry.columns.getValue(field.columns.single())]
        if (old == LoadBadValue) throw LoadRowException(Codes.INVALID, field.name)
        if (old == null || old == "") return null
        val key = text(old, field.name)
        val found = users[key]
        if (found == null) {
            prepared.unmatchedUsers += key
            return null
        }
        return typed(plan, field, found, prepared)
    }

    // The value the rule of a field takes from the row.
    private fun raw(
        entry: PlanEntry,
        field: PlanField,
        row: List<Any?>,
    ): Any? {
        val rule = field.rule

        fun old(column: String): Any? =
            row[entry.columns.getValue(column)].also { if (it == LoadBadValue) throw LoadRowException(Codes.INVALID, field.name) }

        fun present(column: String): Any? = old(column).takeUnless { it is String && Text.trim(it).isEmpty() }
        return when {
            rule.value != null -> {
                rule.value
            }

            rule.sum != null -> {
                val parts = rule.sum.mapNotNull(::present)
                parts.takeIf { it.isNotEmpty() }?.sumOf { number(it, field.name) }
            }

            rule.join != null -> {
                val parts = rule.join.mapNotNull(::present).map { Text.trim(text(it, field.name)) }
                parts.takeIf { it.isNotEmpty() }?.joinToString(rule.separator ?: " ")
            }

            rule.first != null -> {
                rule.first.firstNotNullOfOrNull(::present)
            }

            else -> {
                val value = old(checkNotNull(rule.column))
                // What a transform answers counts, also when it is no value. It gets an object as its JSON text, as it
                // gets every value of a JSON column.
                val given = if (value is JsonField) value.text else value
                mapped(field, if (field.transform == null) value else field.transform.apply(given))
            }
        }
    }

    private fun mapped(
        field: PlanField,
        value: Any?,
    ): Any? {
        val map = field.rule.map
        if (map == null || value == null || value == "") return value
        return map[text(value, field.name)] ?: field.rule.otherwise ?: throw LoadRowException(Codes.UNKNOWN_VALUE, field.name)
    }

    // One branch for each type a field of a request can have.
    @Suppress("CyclomaticComplexMethod", "ThrowsCount")
    private fun typed(
        plan: LoadPlan,
        field: PlanField,
        value: Any,
        prepared: PreparedRow,
    ): Pair<Any, String> {
        val type = field.type
        val wrong = { LoadRowException(Codes.INVALID, field.name) }
        return when {
            type == String::class -> {
                text(value, field.name).let { it to it }
            }

            // JSON text, or an object of a folder source; a column of a JSON type is read as text. The length is the target's to check.
            type == JsonField::class -> {
                val json = value as? JsonField ?: parsedJson(value as? String ?: throw wrong()) ?: throw wrong()
                json to json.text
            }

            type.java.isEnum -> {
                val name = text(value, field.name)
                val constant = type.java.enumConstants.firstOrNull { (it as Enum<*>).name.equals(name, ignoreCase = true) } ?: throw wrong()
                constant to name
            }

            type == Boolean::class -> {
                val flag = value as? Boolean ?: (value as? String)?.lowercase()?.toBooleanStrictOrNull() ?: throw wrong()
                flag to flag.toString()
            }

            type in WHOLE || type in DECIMAL -> {
                numeric(field, value, prepared)
            }

            type == UUID::class -> {
                uuid(value)?.let { it to it.toString() } ?: throw wrong()
            }

            type == LocalDate::class -> {
                date(value)?.let { it to it.format(DateTimeFormatter.ISO_LOCAL_DATE) } ?: throw wrong()
            }

            type == ByteArray::class -> {
                (value as? ByteArray)?.let { it to Base64.getEncoder().encodeToString(it) } ?: throw wrong()
            }

            else -> {
                val read = moment(plan.timeZone, value) ?: throw wrong()
                prepared.inexactTime = prepared.inexactTime || read.inexact
                val moment = read.instant
                val held: Any = if (type == Instant::class) moment else moment.atOffset(ZoneOffset.UTC)
                held to written(moment)
            }
        }
    }

    /** An old value of the history as the field would hold it; [node] is null for no value. */
    class Carried(
        val node: JsonNode?,
    )

    private val CARRIED = JsonMapper.builder().build()

    /** [old] as [field] would hold it (section 7.2); null when it cannot be read as the type of the field. */
    fun carry(
        plan: LoadPlan,
        field: PlanField,
        old: Any?,
    ): Carried? {
        if (old == LoadBadValue) return null
        return try {
            var value = old
            if (value != null && field.transform != null) {
                value = field.transform.apply(if (value is JsonField) value.text else value)
            }
            value = mapped(field, value.takeUnless { it is String && Text.trim(it).isEmpty() })
            if (value is String) {
                checked(value, field.name)
                value = Text.trim(value)
            }
            Carried(value?.let { node(typed(plan, field, it, PreparedRow())) })
        } catch (
            @Suppress("SwallowedException") unreadable: LoadRowException,
        ) {
            null
        }
    }

    // The value as the API of the application shows it.
    private fun node(typed: Pair<Any, String>): JsonNode {
        val (held, canonical) = typed
        val nodes = JsonNodeFactory.instance
        return when (held) {
            is Boolean -> nodes.booleanNode(held)
            is Number -> nodes.numberNode(BigDecimal(canonical))
            is Enum<*> -> CARRIED.valueToTree(held)
            is JsonField -> held.audited()
            else -> nodes.stringNode(canonical)
        }
    }

    private fun parsedJson(text: String): JsonField? =
        try {
            JsonField.parse(text)
        } catch (
            @Suppress("SwallowedException") invalid: IllegalArgumentException,
        ) {
            null
        }

    private fun numeric(
        field: PlanField,
        value: Any,
        prepared: PreparedRow,
    ): Pair<Any, String> {
        var number = number(value, field.name)
        val scale = field.scale
        if (scale != null) {
            // Half away from zero.
            val rounded = number.setScale(scale, RoundingMode.HALF_UP)
            if (rounded.compareTo(number) != 0) {
                prepared.changes += Triple(field.name, "rounded", rounded - number)
                number = rounded
            }
        }
        val canonical = LegacyIds.decimalText(number)
        // Written without trailing zeros, so a whole number held as 5.00 is read as 5.
        val held: Any? =
            try {
                when (field.type) {
                    Byte::class -> number.byteValueExact()
                    Short::class -> number.shortValueExact()
                    Int::class -> number.intValueExact()
                    Long::class -> number.longValueExact()
                    BigInteger::class -> number.toBigIntegerExact()
                    Double::class -> number.toDouble()
                    Float::class -> number.toFloat()
                    else -> BigDecimal(canonical)
                }
            } catch (
                @Suppress("SwallowedException") inexact: ArithmeticException,
            ) {
                null
            }
        return (held ?: throw LoadRowException(Codes.INVALID, field.name)) to canonical
    }

    fun uuid(value: Any): UUID? {
        if (value is UUID) return value
        val hex = (value as? String)?.removeSurrounding("{", "}")?.replace("-", "")
        if (hex == null || !UUID_DIGITS.matches(hex)) return null
        val (high, low) = hex.chunked(UUID_DIGITS_OF_HALF).map { java.lang.Long.parseUnsignedLong(it, HEX) }
        return UUID(high, low)
    }

    private fun date(value: Any): LocalDate? =
        when (value) {
            is LocalDate -> value
            is LocalDateTime -> value.toLocalDate().takeIf { value.toLocalTime().toNanoOfDay() == 0L }
            is String -> parsed { LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE) }
            else -> null
        }

    /** A moment, and whether its local time did not exist or existed twice. */
    class Moment(
        val instant: Instant,
        val inexact: Boolean,
    )

    // A moment without a zone is read in the zone of the mapping: a time that does not exist is moved forward by the
    // gap, a time that exists twice is the earlier one (section 12.1).
    fun moment(
        zone: ZoneId,
        value: Any,
    ): Moment? {
        val local =
            when (value) {
                is Instant -> {
                    return Moment(value, false)
                }

                is OffsetDateTime -> {
                    return Moment(value.toInstant(), false)
                }

                is LocalDateTime -> {
                    value
                }

                is String -> {
                    val time = value.indexOf('T')
                    if (time < 0) return null
                    if (value.substring(time).any { it in "Zz+-" }) {
                        return parsed { OffsetDateTime.parse(value) }?.let { Moment(it.toInstant(), false) }
                    }
                    parsed { LocalDateTime.parse(value) } ?: return null
                }

                else -> {
                    return null
                }
            }
        val offsets = zone.rules.getValidOffsets(local)
        // In a gap there is no offset: the one from before it moves the time forward by the gap. Of two, the first is
        // the earlier.
        val offset = offsets.firstOrNull() ?: zone.rules.getTransition(local).offsetBefore
        return Moment(local.toInstant(offset), offsets.size != 1)
    }

    // In UTC, with up to seven places of a second and no trailing zeros.
    private fun written(moment: Instant): String {
        val utc = moment.atOffset(ZoneOffset.UTC)
        val ticks = (utc.nano / TICK).toString().padStart(TICKS, '0').trimEnd('0')
        return utc.format(MOMENT) + (if (ticks.isEmpty()) "" else ".$ticks") + "Z"
    }

    private fun <T> parsed(parse: () -> T): T? =
        try {
            parse()
        } catch (
            @Suppress("SwallowedException") invalid: DateTimeException,
        ) {
            null
        }

    private fun number(
        value: Any,
        field: String?,
    ): BigDecimal {
        val number =
            when (value) {
                is BigDecimal -> {
                    value
                }

                is BigInteger -> {
                    value.toBigDecimal()
                }

                is Byte, is Short, is Int, is Long -> {
                    BigDecimal.valueOf((value as Number).toLong())
                }

                // The shortest text that gives the same binary number is what the old application showed.
                is Double, is Float -> {
                    value.toString().toBigDecimalOrNull()
                }

                is String -> {
                    Text.trim(value).takeIf(NUMBER::matches)?.let(::BigDecimal)
                }

                else -> {
                    null
                }
            }
        return number ?: throw LoadRowException(Codes.INVALID, field)
    }

    private fun plainText(value: Any): String? =
        when (value) {
            is Double, is Float -> LegacyIds.decimalText(number(value, null))
            else -> LegacyIds.text(value)
        }

    private fun text(
        value: Any,
        field: String?,
    ): String = plainText(value) ?: throw LoadRowException(Codes.INVALID, field)

    // A text that the database could not keep as it is.
    private fun checked(
        text: String,
        field: String?,
    ) {
        if (!Text.isStorable(text)) throw LoadRowException(Codes.INVALID, field)
    }

    /** [number] rounded to [scale] places, half away from zero. */
    fun rounded(
        number: BigDecimal,
        scale: Int,
    ): BigDecimal = number.setScale(scale, RoundingMode.HALF_UP)
}
