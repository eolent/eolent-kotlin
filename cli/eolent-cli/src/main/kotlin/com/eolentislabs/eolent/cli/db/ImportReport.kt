package com.eolentislabs.eolent.cli.db

/**
 * `import/<Module>.import.json`, the same format as eolent-dotnet's: the same fields in the same order, so that one file
 * can be read by both tools. A person edits it; a repeated import keeps what they changed. Where a value is `null` in an
 * object that asks a question, the owner has not answered it. [ReportJson] reads and writes it.
 */
internal class ImportReport(
    var formatVersion: Int = CURRENT_FORMAT,
    var module: String = "",
    var database: String = "",
    var serverVersion: String = "",
    var schema: String = "",
    var django: Boolean = false,
    var compatibility: MutableList<ReportQuestion> = mutableListOf(),
    var entities: MutableList<ReportEntity> = mutableListOf(),
    var tables: MutableList<ReportTable> = mutableListOf(),
    var space: ReportSpace = ReportSpace(),
    var grants: List<String> = emptyList(),
    var risks: List<String> = emptyList(),
    var problems: List<String> = emptyList(),
    /** MySQL only: the jar the driver was loaded from, without its folder. eolent-dotnet has no such field. */
    var driver: String? = null,
    /** What the screens call the entities and fields: proposals that the owner corrects here. */
    var labels: ReportLabels? = null,
) {
    fun table(name: String): ReportTable? = tables.find { it.table == name }

    /** The entities whose tables are all imported: the ones something is made for. */
    fun usable(): List<ReportEntity> = entities.filter { entity -> entity.allTables().all { table(it)?.decision == IMPORT } }

    companion object {
        const val CURRENT_FORMAT = 1
        const val IMPORT = "import"
        const val SKIP = "skip"
    }
}

internal class ReportQuestion(
    var id: String = "",
    var question: String = "",
    /** `safe`, `breaks` or null. */
    var answer: String? = null,
    /** Why the tool gave the answer itself (known of the framework of the other application); null for an answer of the owner. */
    var why: String? = null,
)

internal class ReportEntity(
    var name: String = "",
    var plural: String = "",
    /** The table that holds the identifier: the entity's own table, or the top of a record over several tables. */
    var root: String = "",
    /** The tables every record has a row in, from the root down. */
    var requiredParts: List<String> = emptyList(),
    var optionalParts: MutableList<ReportPart> = mutableListOf(),
    /** A read-only entity over the root alone: writing is never switched on for it. */
    var rootOnly: Boolean = false,
    var writing: ReportWriting = ReportWriting(),
    var delete: Boolean = false,
    var displayField: String? = null,
    /** The owner's columns of the list after the one that names the record: property names and `createdAt`; absent, they are chosen. */
    var columns: List<String>? = null,
    /**
     * The owner's texts that `q` searches besides what names the record; absent, the texts of the list that are a code or a
     * number by their name or unique alone; never one with a list of values.
     */
    var searchBy: List<String>? = null,
    /** What the list can be sorted by besides the order of the key, `createdAt` and `updatedAt` among them: the owner's to change. */
    var sortBy: List<String>? = null,
    /** The properties the list can be filtered by besides `id`: the owner's to change. */
    var filterBy: List<String>? = null,
    var note: String? = null,
) {
    fun allTables(): List<String> = listOf(root) + requiredParts + optionalParts.map { it.table }

    /** The table whose columns are the entity's own: the deepest required part, or the root. */
    fun ownTable(): String = if (rootOnly || requiredParts.isEmpty()) root else requiredParts.last()
}

internal class ReportLabels(
    /** `en` or `other`: the language of the names, which says whether a plural is proposed. The owner's to change. */
    var language: String = ImportLabels.ENGLISH,
    /** By the entity's name: what one record and several of them are called. */
    val entities: java.util.SortedMap<String, ReportEntityLabel> = sortedMapOf(),
    /** By `table.column`: what the field is called. */
    val fields: java.util.SortedMap<String, String> = sortedMapOf(),
    /** Eolent's own note of what the names file or the database said, as proposed last; null where nothing did. */
    var given: ReportGiven? = null,
)

/** The proposals that did not come from the words of the names, by the keys of [ReportLabels]. */
internal class ReportGiven(
    val entities: java.util.SortedMap<String, ReportEntityLabel> = sortedMapOf(),
    val fields: java.util.SortedMap<String, String> = sortedMapOf(),
)

internal class ReportEntityLabel(
    var one: String = "",
    var many: String = "",
)

internal class ReportPart(
    var table: String = "",
    /** The property of the root whose value chooses the part. */
    var chosenBy: String? = null,
    var value: String? = null,
)

internal class ReportWriting(
    var enabled: Boolean = false,
    /** `yes`, `no`, `unknown` or null. */
    var otherApplicationKeepsOtherDataUpToDate: String? = null,
    /** `yes`, `no` or null. */
    var otherApplicationStoppedWriting: String? = null,
)

internal class ReportTable(
    var table: String = "",
    /** `import` or `skip`. */
    var decision: String = ImportReport.IMPORT,
    var reason: String? = null,
    var comment: String? = null,
    var rows: Long = 0,
    var rowsExact: Boolean = false,
    var bytes: Long = 0,
    /** MySQL only: the storage engine when it is not InnoDB. Writing is never switched on for such a table. */
    var engine: String? = null,
    var key: ReportKey? = null,
    var adoption: ReportAdoption? = null,
    /** For a root: its rows that have no row in any part, so no entity but the one over the root shows them. */
    var rowsWithoutPart: Long? = null,
    var triggers: List<String>? = null,
    var checks: List<String>? = null,
    var unique: List<List<String>>? = null,
    /** The columns that lead an index. */
    var indexed: List<String>? = null,
    var columns: MutableList<ReportColumn> = mutableListOf(),
)

internal class ReportKey(
    var column: String = "",
    var type: String = "",
    var databaseType: String = "",
    var generated: Boolean = false,
    /** The value the database gives is a default of the column, not an identity or AUTO_INCREMENT. */
    var fromDefault: Boolean = false,
    /** Whether people use the key as a number; asked where the key is a whole number and no field names a record. */
    var shown: ReportShownKey? = null,
)

internal class ReportShownKey(
    /** `yes`, `no` or null: without an answer the key stays on the server. */
    var answer: String? = null,
    /** The name of the read-only property that shows the key after yes. */
    var property: String = "number",
)

internal class ReportAdoption(
    /**
     * `add` (the script adds the column), `key` (the primary key is a UUID), `present` (the table has it already) or
     * `none` (a part: it shares the root's key).
     */
    var identifier: String = "add",
    /** `xmin`, `add` (a column `eolent_version`), `reuse:<column>` or `absent` (the owner declines: no `ETag`). */
    var version: String = "xmin",
)

internal class ReportColumn(
    var column: String = "",
    var databaseType: String = "",
    var nullable: Boolean = false,
    var default: String? = null,
    /** `field`, `readOnly`, `reference`, `key`, `version`, `secret` or `skip`. */
    var use: String = "field",
    var reason: String? = null,
    var property: String? = null,
    var type: String? = null,
    var length: Int? = null,
    var precision: Int? = null,
    var scale: Int? = null,
    /** A time without a zone: read in the zone the deployment configures (UTC by default). */
    var zone: String? = null,
    var references: ReportReference? = null,
    /** A reference that no foreign key holds: proposed from the name, or written by the owner. It holds after `yes`. */
    var declaredReference: ReportDeclaredReference? = null,
    /** The name has an abbreviation the owner should confirm. */
    var confirmName: Boolean = false,
    var codes: MutableList<ReportCode>? = null,
    var timestamp: ReportTimestamp? = null,
    var required: ReportRequired? = null,
)

internal class ReportDeclaredReference(
    /** The table whose primary key the column holds. */
    var table: String = "",
    /** `yes`, `no` or null. */
    var answer: String? = null,
    /** The rows whose value names no row of the table, when they were counted. */
    var rowsWithoutTarget: Long? = null,
)

internal class ReportReference(
    var table: String = "",
    /** Set when another module imported the table: the manifest then declares a dependency on it. */
    var module: String? = null,
    var entity: String? = null,
    /** True when a foreign key that the database enforces holds it; without that the generated property is optional. */
    var enforced: Boolean? = null,
)

internal class ReportCode(
    var value: String = "",
    /** The name the API shows and accepts; null until the owner gives one (a value without a name is shown as stored). */
    var name: String? = null,
)

internal class ReportTimestamp(
    /** `createdAt` or `updatedAt`. */
    var role: String = "",
    var confirmed: Boolean? = null,
)

/** Where the value of a column comes from when Eolent creates a row: required without a database default, so writing needs an answer. */
internal class ReportRequired(
    /** `request`, `fixed` (with [value]), `timeOfCreate`, `timeOfChange` or null. */
    var answer: String? = null,
    var value: String? = null,
    /** False for a column with a default that the other application may still set on every save. */
    var needed: Boolean = true,
)

internal class ReportSpace(
    var note: String = "",
    var extraBytes: Long = 0,
    var tables: List<ReportSpaceTable> = emptyList(),
)

internal class ReportSpaceTable(
    var table: String = "",
    var rows: Long = 0,
    var bytes: Long = 0,
    var extraBytes: Long = 0,
)

/**
 * A description the owner (or an agent) writes: names of entities and fields, the meaning of codes, and which tables are
 * parts chosen by a value.
 */
internal class ImportDescription(
    val tables: Map<String, TableDescription> = emptyMap(),
)

internal class TableDescription(
    val entity: String? = null,
    val plural: String? = null,
    /** What the screens call one record, in any language: "Itens de venda". */
    val label: String? = null,
    val pluralLabel: String? = null,
    val partOf: PartDescription? = null,
    val columns: Map<String, ColumnDescription> = emptyMap(),
)

internal class PartDescription(
    val chosenBy: String? = null,
    val value: String? = null,
)

internal class ColumnDescription(
    val property: String? = null,
    val codes: Map<String, String> = emptyMap(),
    val label: String? = null,
)
