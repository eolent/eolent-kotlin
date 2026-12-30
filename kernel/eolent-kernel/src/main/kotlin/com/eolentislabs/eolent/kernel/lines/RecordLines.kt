package com.eolentislabs.eolent.kernel.lines

import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import java.util.UUID
import kotlin.reflect.KClass

/**
 * Says whose lines an entity class holds (hub `spec/lines.md`): the class of the record, and the [module] and [entity]
 * of the manifest that this class is, whose `linesOf` names the record. The application refuses to start when the two
 * disagree. The entity class also implements [RecordLine].
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class LinesOf(
    val record: KClass<out RecordWithLines>,
    val module: String,
    val entity: String,
)

/**
 * A line of a record. All three are mapped columns of the entity, under these property names: the data layer reads them,
 * and a list of lines filters and orders by them. The column of [recordId] can have any name (`order_id`). A line is
 * saved only together with its record, which is loaded in the same unit of work: every change of a line is a change of the
 * record. A line never moves to another record.
 */
public interface RecordLine {
    public val id: UUID
    public val recordId: UUID

    /** The place among the lines of the record; the order of the array of the request. */
    public var position: Int
}

/**
 * A record that has lines. It is a versioned entity: the version of a record covers its lines. The data layer calls
 * [linesChanged] before it saves a change of a line of a record that is already stored; the entity gives itself a new
 * version there (the one its `ETag` is made of), as a use case does for a change of the record's own values.
 */
public interface RecordWithLines {
    public fun linesChanged()
}

/** How many lines one record may have (hub `spec/lines.md` section 9, `eolent.lines.max-per-record`). */
public class LineLimit(
    public val maxPerRecord: Int = DEFAULT,
) {
    init {
        require(maxPerRecord in 1..HIGHEST) { "eolent.lines.max-per-record is 1 to $HIGHEST, not $maxPerRecord." }
    }

    /**
     * Refuses more lines than the limit.
     *
     * @throws ValidationException `Eolent.Validation.OutOfRange` at `/lines`.
     */
    public fun check(count: Int) {
        if (count > maxPerRecord) throw ValidationException(listOf(overLimit()))
    }

    /** The item of a set of lines that is over the limit. */
    public fun overLimit(): ValidationItem =
        ValidationItem(
            PlatformErrors.Items.OUT_OF_RANGE,
            ProblemLocation.Pointer("/lines"),
            arguments = mapOf("max" to maxPerRecord),
        )

    public companion object {
        /** The limit of a deployment that sets none. */
        public const val DEFAULT: Int = 500

        /** The highest limit an operator may set. */
        public const val HIGHEST: Int = 2000
    }
}

/** A line of a request with the line of the record that it names; [line] is null for a new line. */
public data class SentLine<L : RecordLine, I : Any>(
    val index: Int,
    val input: I,
    val line: L?,
)

/** What the set of lines of a request does to the lines of a record. */
public data class LineSet<L : RecordLine, I : Any>(
    val sent: List<SentLine<L, I>>,
    val removed: List<L>,
)

/**
 * The rules of the set of lines that a create or an update carries (hub `spec/lines.md` section 3). Every violation is
 * added to the list of the request, which names all of them in one answer.
 */
public object RecordLines {
    private val DUPLICATE = ErrorCode("Eolent.Validation.Duplicate")

    /** The JSON Pointer of a line of the request, or of a property of it (`/lines/3/quantity`). */
    public fun pointerOf(
        index: Int,
        property: String? = null,
    ): String = "/lines/$index" + (property?.let { "/$it" } ?: "")

    /**
     * Matches the lines of a request with the lines the record has (none for a create). A line with an id is that line,
     * one without is new, and a line of the record that no line of the request names is removed. A null entry of [sent] is
     * a line that could not be read and already has its item. Adds `UnknownValue` for an id that is not a line of the
     * record and `Duplicate` for each line of an id that two lines have. A line with such an error is not in the result.
     */
    public fun <L : RecordLine, I : Any> match(
        existing: List<L>,
        sent: List<I?>,
        id: (I) -> String?,
        errors: MutableList<ValidationItem>,
    ): LineSet<L, I> {
        val own = existing.associateBy { it.id }
        val named = sent.map { line -> line?.let(id) }
        val repeated =
            named
                .filterNotNull()
                .groupBy { it.lowercase() }
                .filterValues { it.size > 1 }
                .keys
        val matched = mutableListOf<SentLine<L, I>>()
        val kept = mutableSetOf<UUID>()
        sent.forEachIndexed { index, input ->
            if (input == null) return@forEachIndexed
            val text = named[index]
            if (text == null) {
                matched += SentLine(index, input, null)
            } else if (text.lowercase() in repeated) {
                errors += item(DUPLICATE, index, "id")
            } else {
                val line = runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() }?.let(own::get)
                if (line != null && kept.add(line.id)) {
                    matched += SentLine(index, input, line)
                } else {
                    errors += item(PlatformErrors.Items.UNKNOWN_VALUE, index, "id")
                }
            }
        }
        // A line whose id is in two lines of the request is neither kept nor removed: the request is refused.
        return LineSet(matched, existing.filter { it.id !in kept })
    }

    /**
     * A value that is unique among the lines of a record, judged on the set of the request, which is the set as it will
     * be after the save: adds one item for each of the lines that would end with the same value. A line without the value
     * (null) is not compared. Do not add a unique index for such a rule: a database judges every row as it is written and
     * would refuse a swap of two values that the rule allows. The version of the record keeps two requests from writing
     * its lines at once.
     */
    public fun <I : Any> unique(
        sent: List<I?>,
        value: (I) -> String?,
        property: String,
        errors: MutableList<ValidationItem>,
        code: ErrorCode = DUPLICATE,
    ) {
        sent
            .mapIndexedNotNull { index, line -> line?.let(value)?.let { it to index } }
            .groupBy({ it.first }, { it.second })
            .values
            .filter { it.size > 1 }
            .forEach { same -> same.forEach { errors += item(code, it, property) } }
    }

    private fun item(
        code: ErrorCode,
        index: Int,
        property: String,
    ) = ValidationItem(code, ProblemLocation.Pointer(pointerOf(index, property)))
}
