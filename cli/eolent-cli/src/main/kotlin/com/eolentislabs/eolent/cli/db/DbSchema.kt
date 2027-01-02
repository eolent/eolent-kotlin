package com.eolentislabs.eolent.cli.db

/** A command that cannot go on; the message is for the person and holds nothing of the connection. */
internal class ImportException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

internal enum class DbKind(
    /** The name in `--provider` and in the report's `database`. */
    val provider: String,
) {
    POSTGRESQL("postgresql"),
    MYSQL("mysql"),
}

/** What the reader found in one schema of one database: the catalogue, and a few counts and codes taken from the rows. */
internal class DbSchema(
    val kind: DbKind,
    val serverVersion: String,
    val schema: String,
) {
    val tables = mutableListOf<DbTable>()
    val views = mutableListOf<String>()

    /** For tables that share a key: the counts that help the owner say what belongs together. */
    val sharedKeys = mutableListOf<DbSharedKey>()

    /** For each table that others share the key of: how many of its rows have no row in any of them. */
    val rowsWithoutPart = linkedMapOf<String, Long>()

    /** What the reader could not read (no right, a timeout). */
    val notes = mutableListOf<DbNote>()

    /** What the reader did not look at, because a table has too many rows to be read through. */
    val unchecked = mutableListOf<DbNote>()

    /** The rows of a column that name no row of the table it is said to refer to. */
    val missingTargets = linkedMapOf<MissingTarget, Long>()

    /** MySQL only: the name of the jar the driver was loaded from, without its folder. */
    var driver: String? = null
}

/** A sentence for the report about a table, or about none; it is not said when the table is left out. */
internal data class DbNote(
    val table: String?,
    val text: String,
)

/** A column that is said to hold the key of [target] without a foreign key. */
internal data class MissingTarget(
    val table: String,
    val column: String,
    val target: String,
)

internal class DbTable(
    val name: String,
) {
    var rows = 0L
    var rowsExact = false
    var bytes = 0L
    var comment: String? = null

    /** What the other application calls one row, where it says so in the database (Django's permission names). */
    var verboseName: String? = null

    /** PostgreSQL only: row-level security applies to the user that reads, so it may see only some of the rows. */
    var rowSecurity = false

    /** Why the reader cannot import such a table at all (partitioned, foreign); null when it can. */
    var unsupported: String? = null

    /** MySQL only: the storage engine when it is not InnoDB (no transactions, no foreign keys). */
    var engine: String? = null
    val columns = mutableListOf<DbColumn>()
    val primaryKey = mutableListOf<String>()
    val foreignKeys = mutableListOf<DbForeignKey>()
    val uniques = mutableListOf<DbUnique>()

    /** The columns that lead an index of the whole table, the primary key's among them: no scan to sort or filter by them. */
    val leadingColumns = mutableSetOf<String>()

    val checks = mutableListOf<DbCheck>()
    val triggers = mutableListOf<String>()

    fun column(name: String): DbColumn? = columns.find { it.name == name }
}

internal data class DbColumn(
    val name: String,
    /** The type as the database writes it, for example `numeric(10,2)` or `int unsigned`. */
    val type: String,
    /**
     * The base type name without length, lower case (`varchar`, `int4`, `int`). On MySQL `tinyint(1)` is `tinyint1`
     * and `bit(1)` is `bit1`, its two ways to write yes/no.
     */
    val baseType: String,
    val length: Int? = null,
    val precision: Int? = null,
    val scale: Int? = null,
    val nullable: Boolean = false,
    val default: String? = null,
    /** The database generates the value: an identity, a sequence or AUTO_INCREMENT. */
    val identity: Boolean = false,
    val computed: Boolean = false,
    val comment: String? = null,
    /** The module whose adoption added the column, from its mark; null without one. */
    val addedBy: String? = null,
) {
    /** The distinct short codes of the column: from its check constraint or enum, else seen in the rows. Null when it holds no codes. */
    var codes: List<String>? = null

    // What only MySQL has.
    var unsigned = false

    /** The collation of a text column, for example `utf8mb4_0900_ai_ci`. */
    var collation: String? = null

    /** The database sets the value on every change (`ON UPDATE CURRENT_TIMESTAMP(6)`): it can be the version of a row. */
    var maintained = false

    /** The database writes the column itself on every change, at any precision. */
    var changesItself = false

    /** A date column that holds, or defaults to, a zero date such as `0000-00-00`. */
    var zeroDates = false

    /** A `tinyint(1)` or `bit(1)` column that holds other values than 0 and 1. */
    var otherThanYesNo = false

    /** A `bigint unsigned` column that holds a value too large for a signed 64-bit number. */
    var overflowsLong = false
}

internal data class DbForeignKey(
    val name: String,
    val columns: List<String>,
    val schema: String,
    val table: String,
    val referencedColumns: List<String>,
    /** The database holds every row to it (PostgreSQL: validated; MySQL: always, unless a session switched the check off). */
    val enforced: Boolean = true,
)

internal data class DbUnique(
    val name: String,
    val columns: List<String>,
    val valid: Boolean,
)

internal data class DbCheck(
    val name: String,
    val definition: String,
    val columns: List<String>,
)

/** A table whose primary key is also a foreign key to another table's primary key. */
internal class DbSharedKey(
    val child: String,
    val parent: String,
) {
    /** For each code column of the root: the codes of the root rows that have a row in the child, with how many. */
    val seenWith = sortedMapOf<String, Map<String, Long>>()
}
