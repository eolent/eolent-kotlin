package com.eolentislabs.eolent.cli.db

import java.sql.Connection
import java.sql.ResultSet

/** Reads a PostgreSQL schema from the system catalogue, in one read-only transaction. */
internal class PostgreSqlSchemaReader(
    connection: Connection,
    schema: String,
    exactCountBelow: Long = EXACT_COUNT_BELOW,
) : SchemaReader(connection, schema, exactCountBelow) {
    override fun quote(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

    // A failed statement ends a PostgreSQL transaction unless it ran after a savepoint.
    override fun attempt(work: () -> Unit): Boolean {
        val savepoint = connection.setSavepoint()
        val exception = failed(work)
        if (exception == null) connection.releaseSavepoint(savepoint) else connection.rollback(savepoint)
        return exception == null
    }

    override fun readOnly(work: () -> Unit) {
        try {
            begin()
            work()
        } finally {
            connection.rollback()
        }
    }

    private fun begin() {
        execute("SET TRANSACTION READ ONLY")
        execute("SET LOCAL statement_timeout = '30s'")
        execute("SET LOCAL lock_timeout = '2s'")
    }

    override fun read(): DbSchema {
        connection.autoCommit = false
        connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        connection.isReadOnly = true
        try {
            begin()
            // The driver gives the session this computer's time zone, and a default with a time in it would then read
            // differently from one computer to the next.
            execute("SET LOCAL TimeZone = 'UTC'")
            val version = query("SELECT current_setting('server_version')") { it.getString(1) }.single()
            val result = DbSchema(DbKind.POSTGRESQL, version.substringBefore(' '), schema)
            if (query("SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?", schema) { true }.isEmpty()) {
                throw ImportException("the database has no schema \"$schema\" (or the user may not see it)")
            }
            val tables = readTables(result)
            readColumns(tables)
            readConstraints(tables)
            query("$TRIGGERS $IN_SCHEMA AND NOT t.tgisinternal ORDER BY c.relname, t.tgname", schema) {
                it.getString(1) to it.getString(2)
            }.forEach { (table, trigger) -> tables[table]?.triggers?.add(trigger) }
            readRows(result)
            return result
        } finally {
            connection.rollback()
        }
    }

    private fun readTables(result: DbSchema): Map<String, DbTable> {
        val tables = linkedMapOf<String, DbTable>()
        query("$TABLES $IN_SCHEMA AND c.relkind IN ('r', 'v', 'm', 'p', 'f') ORDER BY c.relname", schema) {
            // A partition is read as its partitioned table.
            if (it.getBoolean(PARTITION)) return@query
            val name = it.getString(1)
            val kind = it.getString(2)
            if (kind == "v" || kind == "m") {
                result.views += name
                return@query
            }
            val table = DbTable(name)
            table.rows = maxOf(it.getDouble(ESTIMATE), -1.0).toLong()
            table.comment = it.getString(COMMENT)
            table.rowSecurity = it.getBoolean(ROW_SECURITY)
            table.unsupported =
                when (kind) {
                    "p" -> "a partitioned table"
                    "f" -> "a foreign table"
                    else -> null
                }
            tables[name] = table
            result.tables += table
        }
        result.tables.filter { it.unsupported == null }.forEach { table ->
            val sized = attempt { table.bytes = query("$SIZE $IN_SCHEMA AND c.relname = ?", schema, table.name) { it.getLong(1) }.single() }
            if (!sized) result.notes += DbNote(table.name, "${table.name}: its size could not be read")
        }
        return tables
    }

    private fun readColumns(tables: Map<String, DbTable>) {
        query("$COLUMNS $IN_SCHEMA AND a.attnum > 0 AND NOT a.attisdropped ORDER BY c.relname, a.attnum", schema) {
            it.getString(1) to column(it)
        }.forEach { (table, column) -> tables[table]?.columns?.add(column) }
    }

    private fun column(row: ResultSet): DbColumn {
        var index = 1
        val name = row.getString(++index)
        val type = row.getString(++index)
        val typeName = row.getString(++index)
        val baseType = if (row.getString(++index) == "b") typeName else "other"
        val modifier = row.getInt(++index)
        val notNull = row.getBoolean(++index)
        val fallback = row.getString(++index)
        val identity = row.getString(++index).isNotEmpty()
        val computed = row.getString(++index).isNotEmpty()
        val comment = row.getString(++index)
        val numeric = baseType == "numeric" && modifier >= VARHDR
        return DbColumn(
            name = name,
            type = type,
            baseType = baseType,
            length = (modifier - VARHDR).takeIf { (baseType == "varchar" || baseType == "bpchar") && modifier > VARHDR },
            precision = (((modifier - VARHDR) shr PRECISION_SHIFT) and PRECISION_MASK).takeIf { numeric },
            scale = ((modifier - VARHDR) and SCALE_MASK).takeIf { numeric },
            nullable = !notNull,
            default = fallback.takeUnless { computed },
            identity = identity || fallback?.startsWith("nextval(") == true,
            computed = computed,
            comment = comment,
            addedBy = AdoptionMarks.addedBy(name, comment),
        )
    }

    private fun readConstraints(tables: Map<String, DbTable>) {
        query("$CONSTRAINTS $IN_SCHEMA AND k.contype IN ('p', 'f', 'c') ORDER BY c.relname, k.conname", schema) { row ->
            val table = tables[row.getString(1)] ?: return@query
            var index = 1
            val name = row.getString(++index)
            val type = row.getString(++index)
            val columns = strings(row, ++index)
            val targetSchema = row.getString(++index)
            val target = row.getString(++index)
            val referenced = strings(row, ++index)
            val definition = row.getString(++index)
            val validated = row.getBoolean(++index)
            when (type) {
                "p" -> table.primaryKey += columns
                "f" -> table.foreignKeys += DbForeignKey(name, columns, targetSchema, target, referenced, validated)
                else -> table.checks += DbCheck(name, definition, columns)
            }
        }
        // Unique rules, constraints and plain unique indexes alike; an index over an expression or a part of the rows says
        // nothing about the column itself.
        query("$INDEXES $IN_SCHEMA AND $WHOLE ORDER BY c.relname, x.relname", schema) {
            val index = DbUnique(it.getString(2), strings(it, UNIQUE_COLUMNS), it.getBoolean(VALID))
            Triple(it.getString(1), index, it.getBoolean(IS_UNIQUE) to it.getBoolean(IS_PRIMARY))
        }.forEach { (name, index, kind) ->
            val table = tables[name] ?: return@forEach
            if (index.valid) index.columns.firstOrNull()?.let(table.leadingColumns::add)
            if (kind.first && !kind.second) table.uniques.add(index)
        }
    }

    private fun strings(
        row: ResultSet,
        column: Int,
    ): List<String> = (row.getArray(column)?.array as? Array<*>)?.map { it.toString() }.orEmpty()

    private companion object {
        const val IN_SCHEMA = "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ?"

        const val TABLES =
            "SELECT c.relname, c.relkind::text, c.reltuples::float8, pg_catalog.obj_description(c.oid, 'pg_class'), " +
                "c.relispartition, pg_catalog.row_security_active(c.oid) FROM pg_catalog.pg_class c"
        const val ESTIMATE = 3
        const val COMMENT = 4
        const val PARTITION = 5
        const val ROW_SECURITY = 6

        const val SIZE = "SELECT pg_catalog.pg_total_relation_size(c.oid) FROM pg_catalog.pg_class c"

        // A domain is read as its base type, with the domain's own "not null" and default.
        val COLUMNS =
            """
            SELECT c.relname, a.attname,
              pg_catalog.format_type(a.atttypid, a.atttypmod),
              CASE WHEN t.typtype = 'd' THEN b.typname ELSE t.typname END,
              CASE WHEN t.typtype = 'd' THEN b.typtype::text ELSE t.typtype::text END,
              CASE WHEN t.typtype = 'd' THEN t.typtypmod ELSE a.atttypmod END,
              a.attnotnull OR (t.typtype = 'd' AND t.typnotnull),
              COALESCE(pg_catalog.pg_get_expr(d.adbin, d.adrelid), CASE WHEN t.typtype = 'd' THEN t.typdefault END),
              a.attidentity::text, a.attgenerated::text,
              pg_catalog.col_description(c.oid, a.attnum)
            FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
            JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
            LEFT JOIN pg_catalog.pg_type b ON b.oid = t.typbasetype
            LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
            """.trimIndent()

        // The type modifier of varchar(n) and numeric(p,s), as PostgreSQL packs it.
        const val VARHDR = 4
        const val PRECISION_SHIFT = 16
        const val PRECISION_MASK = 0xffff
        const val SCALE_MASK = 0x7ff

        val CONSTRAINTS =
            """
            SELECT c.relname, k.conname, k.contype::text,
              ARRAY(SELECT a.attname::text FROM unnest(k.conkey) WITH ORDINALITY AS u(n, o) JOIN pg_catalog.pg_attribute a ON a.attrelid = k.conrelid AND a.attnum = u.n ORDER BY u.o),
              fn.nspname, f.relname,
              ARRAY(SELECT a.attname::text FROM unnest(k.confkey) WITH ORDINALITY AS u(n, o) JOIN pg_catalog.pg_attribute a ON a.attrelid = k.confrelid AND a.attnum = u.n ORDER BY u.o),
              pg_catalog.pg_get_constraintdef(k.oid), k.convalidated
            FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            LEFT JOIN pg_catalog.pg_class f ON f.oid = k.confrelid
            LEFT JOIN pg_catalog.pg_namespace fn ON fn.oid = f.relnamespace
            """.trimIndent()

        const val TRIGGERS =
            "SELECT c.relname, t.tgname FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid"

        val INDEXES =
            """
            SELECT c.relname, x.relname, i.indisvalid,
              ARRAY(SELECT a.attname::text FROM unnest(i.indkey::int2[]) WITH ORDINALITY AS u(n, o) JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = u.n WHERE u.o <= i.indnkeyatts ORDER BY u.o),
              i.indisunique, i.indisprimary
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class c ON c.oid = i.indrelid
            JOIN pg_catalog.pg_class x ON x.oid = i.indexrelid
            """.trimIndent()

        // A hash, GIN, GiST or BRIN index gives a list no order; a unique index is always a B-tree.
        const val WHOLE =
            "i.indpred IS NULL AND i.indexprs IS NULL AND x.relam = (SELECT oid FROM pg_catalog.pg_am WHERE amname = 'btree')"
        const val VALID = 3
        const val UNIQUE_COLUMNS = 4
        const val IS_UNIQUE = 5
        const val IS_PRIMARY = 6
    }
}
