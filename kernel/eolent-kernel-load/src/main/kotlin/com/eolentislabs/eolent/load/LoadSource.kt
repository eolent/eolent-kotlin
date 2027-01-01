package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.json.JsonField
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** An old system that is read and never written (hub `spec/load.md` section 4). */
public fun interface LoadSource {
    /** Opens the one snapshot of a run. */
    public fun open(): LoadSnapshot
}

/** The old system as it was at one moment. */
public interface LoadSnapshot : AutoCloseable {
    /** When the snapshot was taken. */
    public val readAt: Instant

    /** Whether the user of the source can write one of the tables; the run says so. False when there is no such notion. */
    public fun canWrite(tables: List<String>): Boolean

    /**
     * Gives [row] the rows that [read] names, in ascending order of its key, one at a time. Each holds one value per
     * column of [LoadRead.columns], null for none, and [LoadBadValue] for a value that cannot be given truthfully.
     */
    public fun read(
        read: LoadRead,
        row: (List<Any?>) -> Unit,
    )
}

/** A value of the old database that cannot be read as it is: the row that uses it is rejected. */
public data object LoadBadValue

/** A column of the table of an entry ([join] null), or of one of its joins. */
public data class LoadColumn(
    val join: Int?,
    val name: String,
)

/** A further table of the same record: its [column] equals the column [of] of the table of the entry. */
public data class LoadJoin(
    val table: String,
    val column: String,
    val of: String,
)

/** What one entry of a mapping reads. */
public class LoadRead(
    /** The table of the entry. */
    public val from: String,
    /** One SELECT that is read in place of [from]. */
    public val query: String?,
    public val joins: List<LoadJoin>,
    /** The columns to read; the key columns are the first [keyLength]. */
    public val columns: List<LoadColumn>,
    public val keyLength: Int,
    /** Whether a column of the result of [query] must never be read. */
    public val isSecret: (String) -> Boolean,
)

/**
 * A folder with one file `<table>.json` per table, an array of objects whose properties are the columns (hub
 * `spec/load.md` section 4). For development and tests: a table is read whole into memory.
 */
public class FolderLoadSource(
    private val folder: Path,
) : LoadSource {
    override fun open(): LoadSnapshot = Snapshot(folder)

    private class Snapshot(
        private val folder: Path,
    ) : LoadSnapshot {
        private val tables = HashMap<String, List<Map<String, Any?>>>()

        override val readAt: Instant = Instant.now()

        override fun canWrite(tables: List<String>): Boolean = false

        override fun read(
            read: LoadRead,
            row: (List<Any?>) -> Unit,
        ) {
            if (read.query != null) throw LoadRefusedException("A folder of files cannot run a query.")
            val rows = table(read.from)
            val joins =
                read.joins.map { join ->
                    table(join.table)
                        .mapNotNull { other -> text(other, join.column)?.let { it to other } }
                        .groupBy({ it.first }, { it.second })
                }
            val output = ArrayList<List<Any?>>()
            for (one in rows) {
                var combined = listOf(emptyList<Map<String, Any?>?>())
                for ((i, join) in read.joins.withIndex()) {
                    val matches = text(one, join.of)?.let { joins[i][it] } ?: listOf(null)
                    combined = combined.flatMap { earlier -> matches.map { earlier + it } }
                }
                for (joined in combined) {
                    output += read.columns.map { if (it.join == null) one[it.name] else joined[it.join]?.get(it.name) }
                }
            }
            // By the values of the key as they are read, since a column of the key may come from a joined table: rows
            // with the same key follow one another, as from a database.
            output.sortWith { a, b -> (0 until read.keyLength).firstNotNullOfOrNull { compare(a[it], b[it]).takeIf { c -> c != 0 } } ?: 0 }
            output.forEach(row)
        }

        override fun close(): Unit = tables.clear()

        private fun text(
            row: Map<String, Any?>,
            column: String,
        ): String? = row[column]?.let(LegacyIds::text)

        private fun compare(
            a: Any?,
            b: Any?,
        ): Int =
            if (a is BigDecimal && b is BigDecimal) {
                a.compareTo(b)
            } else {
                compareValues(a?.let(LegacyIds::text), b?.let(LegacyIds::text))
            }

        private fun table(name: String): List<Map<String, Any?>> =
            tables.getOrPut(name) {
                val path = folder.resolve("$name.json")
                if (!Files.isRegularFile(path)) throw LoadRefusedException("The folder has no file $name.json.")
                val root =
                    try {
                        Files.newInputStream(path).use { mapper.readTree(it) }
                    } catch (
                        @Suppress("SwallowedException") invalid: JacksonException,
                    ) {
                        null
                    }
                if (root == null || !root.isArray || !root.values().all { it.isObject }) {
                    throw LoadRefusedException("$name.json is not an array of objects.")
                }
                root.values().map { item -> item.properties().associate { it.key to value(it.value) } }
            }

        private fun value(node: JsonNode): Any? =
            when {
                node.isNull -> null

                node.isString -> node.asString().let { if (Text.isStorable(it)) it else LoadBadValue }

                node.isBoolean -> node.booleanValue()

                node.isNumber -> node.decimalValue()

                // An object is a value of a JSON field and of nothing else (hub spec/load.md).
                node.isObject -> JsonField.of(node).takeIf { it.isAcceptable } ?: LoadBadValue

                else -> LoadBadValue
            }

        private companion object {
            val mapper: JsonMapper =
                JsonMapper
                    .builder()
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .build()
        }
    }
}
