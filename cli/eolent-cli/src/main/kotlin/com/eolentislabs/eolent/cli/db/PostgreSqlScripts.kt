package com.eolentislabs.eolent.cli.db

/** The PostgreSQL statements, with the text eolent-dotnet writes. */
@Suppress("TooManyFunctions") // One function per part of the script, as eolent-dotnet has them.
internal class PostgreSqlScripts(
    private val schema: DbSchema,
    private val module: String,
) {
    fun session(): List<ScriptStep> =
        listOf(
            ScriptStep("no statement timeout in this session", "SET statement_timeout = 0;"),
            ScriptStep("no lock timeout in this session, except where a statement sets its own", "SET lock_timeout = 0;"),
        )

    fun longTransactions(): ScriptStep =
        ScriptStep(
            "list long transactions, which make the statements below wait",
            """
            DO $TAG
            DECLARE t record;
            BEGIN
              FOR t IN SELECT pid, usename, state, now() - xact_start AS age FROM pg_catalog.pg_stat_activity
                       WHERE datname = current_database() AND pid <> pg_backend_pid() AND xact_start < now() - interval '5 seconds' ORDER BY xact_start
              LOOP
                RAISE NOTICE 'long transaction: process %, user %, %, open for %', t.pid, t.usename, t.state, t.age;
              END LOOP;
            END
            $TAG;
            """.trimIndent(),
        )

    @Suppress("LongMethod") // The steps of one table in their order.
    fun adopt(entry: ReportTable): List<ScriptStep> {
        val table = quote(schema.schema) + "." + quote(entry.table)
        val key = quote(entry.key!!.column)
        val relation = relation(table)
        val check = AdoptionMarks.checkName(DbKind.POSTGRESQL, entry.table)
        val index = AdoptionMarks.indexName(DbKind.POSTGRESQL, entry.table)
        val indexName = quote(schema.schema) + "." + quote(index)
        val ofColumn = "SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = $relation AND attname = 'eolent_id'"
        val column = "EXISTS ($ofColumn AND NOT attisdropped)"
        val required = "EXISTS ($ofColumn AND attnotnull)"
        val constraint = "EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = $relation AND conname = ${literal(check)})"
        val uuid = if (AdoptionScripts.major(schema) >= UUID_V7) "uuidv7()" else "gen_random_uuid()"
        val valid = "EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass(${literal(indexName)}) AND indisvalid)"
        val ours = ourIndex(relation, indexName)
        val name = entry.table

        return listOf(
            // The mark is written in the transaction that adds the column, so there is never a column of this script without it.
            locked(
                "$name: add eolent_id, marked as added here",
                "NOT $column",
                "ALTER TABLE $table ADD COLUMN eolent_id uuid;\n        ${markIt(table)}",
            ),
            restoreMark(name),
            ScriptStep(
                "$name: stop at an eolent_id that this adoption did not add",
                """
                DO $TAG
                BEGIN
                  IF NOT {marked} THEN
                    RAISE EXCEPTION 'eolent_id of % is not a column that this adoption added: run eolent db import again', {table};
                  END IF;
                END
                $TAG;
                """.trimIndent().replace("{marked}", marked(relation)).replace("{table}", literal(table)),
            ),
            locked(
                "$name: give new rows an identifier",
                "NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attrdef d JOIN pg_catalog.pg_attribute a ON a.attrelid = d.adrelid " +
                    "AND a.attnum = d.adnum WHERE d.adrelid = $relation AND a.attname = 'eolent_id')",
                "ALTER TABLE $table ALTER COLUMN eolent_id SET DEFAULT $uuid",
            ),
            fill(name, table, key, uuid),
            locked(
                "$name: a check that every row has an identifier, not yet verified",
                "NOT $required AND NOT $constraint",
                "ALTER TABLE $table ADD CONSTRAINT ${quote(check)} CHECK (eolent_id IS NOT NULL) NOT VALID",
            ),
            locked(
                "$name: verify the check (writes go on meanwhile)",
                "EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = $relation AND conname = ${literal(check)} " +
                    "AND NOT convalidated)",
                "ALTER TABLE $table VALIDATE CONSTRAINT ${quote(check)}",
            ),
            locked(
                "$name: make eolent_id required (no new scan)",
                "NOT $required",
                "ALTER TABLE $table ALTER COLUMN eolent_id SET NOT NULL",
            ),
            locked("$name: drop the check, which is no longer needed", constraint, "ALTER TABLE $table DROP CONSTRAINT ${quote(check)}"),
            locked(
                "$name: drop an index that a stopped run left invalid",
                "$ours AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass(${literal(indexName)}) " +
                    "AND NOT indisvalid)",
                "DROP INDEX $indexName",
            ),
            // CONCURRENTLY waits for older transactions without blocking anybody, so it has no timeout: one would leave
            // an invalid index behind.
            ScriptStep(
                "$name: the unique index, built while writes go on",
                "CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS ${quote(index)} ON $table (eolent_id);",
            ),
            ScriptStep(
                "$name: check the index",
                """
                DO $TAG
                BEGIN
                  IF NOT ({ours} AND {valid}) THEN
                    RAISE EXCEPTION 'the unique index of eolent_id is missing or invalid: run the script again; if another index has the name %, rename it first', {name};
                  END IF;
                END
                $TAG;
                """.trimIndent().replace("{ours}", ours).replace("{valid}", valid).replace("{name}", literal(indexName)),
            ),
        )
    }

    fun rollback(name: String): List<ScriptStep> {
        val table = quote(schema.schema) + "." + quote(name)
        val relation = relation(table)
        val check = AdoptionMarks.checkName(DbKind.POSTGRESQL, name)
        val indexName = quote(schema.schema) + "." + quote(AdoptionMarks.indexName(DbKind.POSTGRESQL, name))
        val ours = ourIndex(relation, indexName)
        return listOf(
            restoreMark(name),
            ScriptStep(
                "$name: name an index of the adoption's name that is not the adoption's",
                """
                DO $TAG
                BEGIN
                  IF to_regclass({name}) IS NOT NULL AND NOT {ours} THEN
                    RAISE NOTICE 'the index % is not the one this adoption added: it is left as it is', {name};
                  END IF;
                END
                $TAG;
                """.trimIndent().replace("{ours}", ours).replace("{name}", literal(indexName)),
            ),
            // Not CONCURRENTLY, which cannot be run on a condition: dropping takes the lock for a moment only, as
            // dropping the column below does.
            locked("$name: drop the unique index that the adoption added", "$ours AND ${marked(relation)}", "DROP INDEX $indexName"),
            locked(
                "$name: drop the check",
                "EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = $relation AND conname = ${literal(check)})",
                "ALTER TABLE $table DROP CONSTRAINT ${quote(check)}",
            ),
            locked("$name: drop eolent_id, if this adoption added it", marked(relation), "ALTER TABLE $table DROP COLUMN eolent_id"),
        )
    }

    // A statement that needs a lock on a table: it waits for it a short while only, and tries again after a pause in
    // which the others go on.
    private fun locked(
        title: String,
        condition: String,
        statement: String,
    ): ScriptStep =
        ScriptStep(
            title,
            """
            DO $TAG
            BEGIN
              FOR attempt IN 1..$ATTEMPTS LOOP
                BEGIN
                  IF {condition} THEN
                    PERFORM set_config('lock_timeout', '${LOCK_TIMEOUT}ms', true);
                    {statement};
                  END IF;
                  RETURN;
                EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
                  RAISE NOTICE 'the table is in use, trying again (attempt %)', attempt;
                END;
                PERFORM pg_sleep(1);
              END LOOP;
              RAISE EXCEPTION 'the lock was not got: run the script again when the long transactions have ended';
            END
            $TAG;
            """.trimIndent().replace("{condition}", condition).replace("{statement}", statement),
        )

    private fun fill(
        name: String,
        table: String,
        key: String,
        uuid: String,
    ): ScriptStep =
        ScriptStep(
            "$name: give the existing rows an identifier, $BATCH at a time",
            """
            DO $TAG
            DECLARE
              eolent_last {table}.{key}%TYPE;
              eolent_max {table}.{key}%TYPE;
              eolent_upto {table}.{key}%TYPE;
              eolent_attempt int;
            BEGIN
              -- Rows added from now on have an identifier already, so the walk ends at the last key of now.
              SELECT {key} INTO eolent_max FROM {table} ORDER BY {key} DESC LIMIT 1;
              IF eolent_max IS NULL THEN RETURN; END IF;
              LOOP
                eolent_upto := NULL;
                IF eolent_last IS NULL THEN
                  SELECT k INTO eolent_upto FROM (SELECT {key} AS k FROM {table} ORDER BY {key} LIMIT $BATCH) AS b ORDER BY k DESC LIMIT 1;
                ELSE
                  EXECUTE 'SELECT k FROM (SELECT {qkey} AS k FROM {qtable} WHERE {qkey} > ${D}1 ORDER BY {qkey} LIMIT $BATCH) AS b ORDER BY k DESC LIMIT 1' INTO eolent_upto USING eolent_last;
                END IF;
                EXIT WHEN eolent_upto IS NULL;
                eolent_attempt := 0;
                LOOP
                  BEGIN
                    PERFORM set_config('lock_timeout', '${LOCK_TIMEOUT}ms', true);
                    IF eolent_last IS NULL THEN
                      EXECUTE 'UPDATE {qtable} SET eolent_id = {uuid} WHERE {qkey} <= ${D}1 AND eolent_id IS NULL' USING eolent_upto;
                    ELSE
                      EXECUTE 'UPDATE {qtable} SET eolent_id = {uuid} WHERE {qkey} > ${D}1 AND {qkey} <= ${D}2 AND eolent_id IS NULL' USING eolent_last, eolent_upto;
                    END IF;
                    EXIT;
                  EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
                    eolent_attempt := eolent_attempt + 1;
                    IF eolent_attempt >= $ATTEMPTS THEN RAISE; END IF;
                  END;
                  PERFORM pg_sleep(1);
                END LOOP;
                COMMIT;
                eolent_last := eolent_upto;
                EXIT WHEN eolent_last >= eolent_max;
              END LOOP;
            END
            $TAG;
            """.trimIndent()
                // Inside the text of an EXECUTE an apostrophe is written twice.
                .replace("{qtable}", table.replace("'", "''"))
                .replace("{qkey}", key.replace("'", "''"))
                .replace("{table}", table)
                .replace("{key}", key)
                .replace("{uuid}", uuid),
        )

    private fun quote(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

    private fun literal(value: String): String = AdoptionScripts.literal(value)

    private fun relation(table: String): String = "to_regclass(${literal(table)})"

    // Whether the index of the adoption's name is the one it makes: unique, on eolent_id of this table and nothing
    // else. A name alone says nothing.
    private fun ourIndex(
        relation: String,
        indexName: String,
    ): String =
        "EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND " +
            "a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass(${literal(indexName)}) AND i.indrelid = $relation AND " +
            "i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id')"

    private fun markIt(table: String): String = "COMMENT ON COLUMN $table.eolent_id IS ${literal(AdoptionMarks.COMMENT + module)}"

    private fun marked(relation: String): String =
        "EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = $relation AND a.attname = 'eolent_id' AND " +
            "NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = ${literal(AdoptionMarks.COMMENT + module)})"

    // A mark that was lost (a tool that rewrites comments) is put back where the names of the index or the check show
    // whose column it is.
    private fun restoreMark(name: String): ScriptStep {
        val table = quote(schema.schema) + "." + quote(name)
        val relation = relation(table)
        val index = quote(schema.schema) + "." + quote(AdoptionMarks.indexName(DbKind.POSTGRESQL, name))
        val check = literal(AdoptionMarks.checkName(DbKind.POSTGRESQL, name))
        return locked(
            "$name: put the mark back on an eolent_id that has the names of this script",
            "EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = $relation AND a.attname = 'eolent_id' AND " +
                "NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) IS NULL) " +
                "AND (${ourIndex(relation, index)} OR EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = " +
                "$relation AND conname = $check))",
            markIt(table),
        )
    }

    private companion object {
        const val LOCK_TIMEOUT = 500
        const val ATTEMPTS = 240
        const val BATCH = 5000
        const val UUID_V7 = 18
        const val D = "$"
        const val TAG = "${D}eolent$D"
    }
}
