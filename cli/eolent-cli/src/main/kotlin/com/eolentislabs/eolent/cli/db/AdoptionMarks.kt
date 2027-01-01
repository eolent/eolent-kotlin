package com.eolentislabs.eolent.cli.db

import java.security.MessageDigest

/**
 * How the columns that the adoption adds are told from columns of the same name that somebody else made. The column is
 * marked when it is added (a column comment), with the name of the module, so that an import without its earlier report
 * still knows what a rollback may remove. The fixed names of the index and the check are a second sign.
 */
internal object AdoptionMarks {
    /** The text of the column comment, before the name of the module. */
    const val COMMENT = "eolent db import: added by the adoption of module "

    const val IDENTIFIER = "eolent_id"
    const val VERSION = "eolent_version"

    fun indexName(
        kind: DbKind,
        table: String,
    ): String = name(table, "_eolent_id_uq", limit(kind))

    fun checkName(
        kind: DbKind,
        table: String,
    ): String = name(table, "_eolent_id_nn", limit(kind))

    /** The module a column comment names, when the column is one of the adoption's two. */
    fun addedBy(
        column: String,
        comment: String?,
    ): String? =
        comment
            ?.takeIf { (column == IDENTIFIER || column == VERSION) && it.startsWith(COMMENT) }
            ?.removePrefix(COMMENT)

    /** Whether `eolent_id` of this table is one that the adoption of this module added. */
    fun addedIdentifier(
        kind: DbKind,
        table: DbTable,
        module: String,
    ): Boolean {
        val column = table.column(IDENTIFIER) ?: return false
        return if (column.addedBy != null) {
            column.addedBy == module
        } else {
            table.uniques.any { it.name == indexName(kind, table.name) && it.columns == listOf(IDENTIFIER) } ||
                table.checks.any { it.name == checkName(kind, table.name) }
        }
    }

    /** Whether `eolent_version` of this table is a column that the adoption of this module added. */
    fun addedVersion(
        table: DbTable,
        module: String,
    ): Boolean = table.column(VERSION)?.addedBy == module

    private const val POSTGRESQL_LIMIT = 63
    private const val MYSQL_LIMIT = 64
    private const val HASH_BYTES = 4

    private fun limit(kind: DbKind): Int = if (kind == DbKind.MYSQL) MYSQL_LIMIT else POSTGRESQL_LIMIT

    // A name that is too long for the database keeps its start and gets a hash of the whole.
    private fun name(
        table: String,
        suffix: String,
        limit: Int,
    ): String {
        val name = table + suffix
        if (name.toByteArray().size <= limit) return name
        val hash =
            MessageDigest
                .getInstance("SHA-256")
                .digest(name.toByteArray())
                .take(HASH_BYTES)
                .joinToString("") { "%02x".format(it) }
        var head = table
        // The hash and the underscore before it.
        while (head.toByteArray().size > limit - suffix.length - (hash.length + 1)) head = head.dropLast(1)
        return "${head}_$hash$suffix"
    }
}
