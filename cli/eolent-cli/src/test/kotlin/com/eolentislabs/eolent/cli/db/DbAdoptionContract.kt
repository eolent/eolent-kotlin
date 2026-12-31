package com.eolentislabs.eolent.cli.db

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The adoption and rollback scripts as the command writes them: run one statement at a time, stopped after every
 * statement and run again, and rolled back to the schema of before. The same on both databases.
 */
internal abstract class DbAdoptionContract {
    @TempDir
    lateinit var folder: Path

    protected val run by lazy { DbImportFolder(folder) }

    /** A new database with the sample shop, and nothing adopted. */
    protected abstract fun newShop()

    protected abstract fun import(vararg words: String)

    protected abstract fun connect(): Connection

    /** The connection string of the shop. */
    protected abstract fun connectionString(): String

    /** What a command needs besides it (the MySQL driver). */
    protected open val driverWords: List<String> = emptyList()

    /** The tables, columns, indexes and constraints as they are. */
    protected abstract fun snapshot(): List<String>

    protected abstract val provider: String

    /** The tables of the stops: fewer, where a change of a table takes long. */
    protected open val stopped: Array<String> = emptyArray()

    protected fun statements(script: String): List<String> {
        val path = run.path("Shop.$script.$provider.sql")
        if (!path.exists()) return emptyList()
        return AdoptionScripts.parse(run.read("Shop.$script.$provider.sql")).flatMap { step ->
            // On MySQL a step is a few statements; a client can stop after any of them.
            if (provider == "mysql") step.sql.split(Regex(";(\n|$)")).filter { it.isNotBlank() } else listOf(step.sql)
        }
    }

    protected fun execute(statements: List<String>) {
        connect().use { connection ->
            statements.forEach { sql ->
                try {
                    connection.createStatement().use { it.execute(sql) }
                } catch (exception: SQLException) {
                    throw AssertionError("${exception.message}\n$sql", exception)
                }
            }
        }
    }

    protected fun values(sql: String): List<String> =
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows ->
                    buildList {
                        while (rows.next()) {
                            add((1..rows.metaData.columnCount).joinToString(" ") { rows.getString(it) ?: "null" })
                        }
                    }
                }
            }
        }

    private fun assertAdopted(tables: List<String>) {
        tables.forEach { table ->
            assertEquals(
                values("SELECT COUNT(*), COUNT(*) FROM shop.$table"),
                values("SELECT COUNT(eolent_id), COUNT(DISTINCT eolent_id) FROM shop.$table"),
                table,
            )
        }
    }

    @Test
    fun `a script stopped after any statement runs again and rolls back to the schema of before`() {
        newShop()
        import(*stopped)
        val adopt = statements("adopt")
        val rollback = statements("rollback")
        val before = snapshot()

        execute(adopt)
        val adopted = snapshot()
        assertNotEquals(before, adopted)
        assertAdopted(listOf("categories", "products"))
        // The report after the adoption asks for the same columns, so the scripts stay what they were.
        import()
        assertEquals(adopt, statements("adopt"))
        assertEquals(rollback, statements("rollback"))
        execute(rollback)
        assertEquals(before, snapshot())

        for (stop in 1..adopt.size) {
            execute(adopt.take(stop))
            execute(adopt)
            assertEquals(adopted, snapshot(), "adoption stopped after statement $stop: ${adopt[stop - 1]}")
            execute(rollback)
            assertEquals(before, snapshot(), "rollback after a stop at statement $stop")
        }
        for (stop in 1..rollback.size) {
            execute(adopt)
            execute(rollback.take(stop))
            execute(rollback)
            assertEquals(before, snapshot(), "rollback stopped after statement $stop: ${rollback[stop - 1]}")
        }
        println("$provider: ${adopt.size} adoption and ${rollback.size} rollback statements, each stopped after")
    }

    @Test
    fun `the rollback removes what was added also when the report is lost at any point`() {
        newShop()
        import(*stopped)
        val forward = statements("adopt")
        val before = snapshot()

        // Every change of a table is one statement; the settings around it change nothing.
        val changes = forward.indices.filter { "PREPARE" !in forward[it] && !forward[it].startsWith("SET SESSION") }
        for (stop in changes.map { it + 1 }.filterIndexed { index, _ -> index % LOST_EVERY == 0 } + forward.size) {
            import(*stopped)
            execute(forward.take(stop))
            forget()
            import(*stopped)
            execute(statements("rollback"))
            assertEquals(before, snapshot(), "stopped after statement $stop")
        }

        // Stopped half way and finished by the scripts of the new import.
        import(*stopped)
        execute(forward.take(forward.size / 2))
        forget()
        import(*stopped)
        execute(statements("adopt"))
        assertAdopted(listOf("categories", "products"))
        forget()
        import(*stopped)
        assertTrue(run.report().risks.none { "did not add it" in it }, run.report().risks.toString())
        execute(statements("rollback"))
        assertEquals(before, snapshot())
    }

    private fun forget() {
        listOf("Shop.import.json", "Shop.rollback.$provider.sql").map(run::path).filter { it.exists() }.forEach { it.deleteExisting() }
    }

    @Test
    fun `a rollback script with steps is not replaced by one without`() {
        newShop()
        import()
        val rollback = run.read("Shop.rollback.$provider.sql")

        run.change { report -> report.tables.forEach { it.decision = "skip" } }
        import()

        assertEquals(rollback, run.read("Shop.rollback.$provider.sql"))
        assertTrue("kept" in run.output, run.output)
    }

    @Test
    fun `a column of the adoption's name that somebody else added stops the script and stays`() {
        newShop()
        import(*stopped)
        execute(listOf("ALTER TABLE shop.categories ADD eolent_id int"))
        val theirs = snapshot()

        val failure = assertFailsWith<AssertionError> { execute(statements("adopt")) }
        assertTrue("eolent" in failure.message!!, failure.message)
        execute(statements("rollback"))

        assertTrue(snapshot().any { "categories" in it && "eolent_id" in it })
        assertEquals(theirs.filter { "categories" in it }, snapshot().filter { "categories" in it })
    }

    @Test
    fun `the rollback leaves an index of the same name on another column`() {
        newShop()
        import(*stopped)
        execute(statements("adopt"))
        val kind = if (provider == "mysql") DbKind.MYSQL else DbKind.POSTGRESQL
        val index = AdoptionMarks.indexName(kind, "categories")
        execute(
            listOf(
                if (kind == DbKind.MYSQL) "DROP INDEX $index ON shop.categories" else "DROP INDEX shop.$index",
                "CREATE INDEX $index ON shop.categories (name)",
            ),
        )

        execute(statements("rollback"))

        assertTrue(snapshot().any { index in it }, snapshot().toString())
        assertTrue(snapshot().none { "categories eolent_id " in it })
    }

    private fun adopt(vararg words: String): Int =
        run.command(connectionString(), listOf("db", "adopt", "--module", "Shop", "--connection", "SHOP_DB") + driverWords + words)

    private fun databaseName(): String = if (provider == "mysql") "shop" else values("SELECT current_database()").single()

    // The shop imported, with the owner's word that its application stands the adoption.
    private fun imported() {
        newShop()
        import()
        run.change { report -> report.compatibility.forEach { it.answer = "safe" } }
        import()
    }

    @Test
    fun `adopt shows what it would run and runs it only for the typed name`() {
        imported()
        val before = snapshot()
        val name = databaseName()

        assertEquals(0, adopt(), run.output)
        assertTrue("Database: $name" in run.output, run.output)
        assertTrue("nothing was run" in run.output, run.output)
        assertEquals(1, adopt("--apply"), run.output)
        assertTrue("--database" in run.output, run.output)
        run.typed = "another"
        assertEquals(1, adopt("--apply"), run.output)
        assertEquals(1, adopt("--apply", "--database", "another"), run.output)
        assertTrue("the name of the database ($name)" in run.output, run.output)
        assertEquals(before, snapshot())
        assertTrue(!run.path("Shop.applied.json").exists())

        run.typed = name
        assertEquals(0, adopt("--apply"), run.output)
        assertAdopted(listOf("categories", "products"))
        assertTrue("\"outcome\" : \"applied\"" in run.read("Shop.applied.json"), run.read("Shop.applied.json"))
        // Again: the statements see that everything is there.
        assertEquals(0, adopt("--apply"), run.output)

        // A table that the module does not import is none of the script's business, the rollback's least of all.
        execute(listOf("CREATE TABLE shop.brands (brand_id integer NOT NULL PRIMARY KEY, name varchar(50) NOT NULL)"))
        run.typed = null
        assertEquals(0, adopt("--rollback", "--apply", "--database", name), run.output)
        execute(listOf("DROP TABLE shop.brands"))
        assertEquals(before, snapshot())
    }

    @Test
    fun `adopt refuses an unanswered question, an edited script and a database that changed`() {
        imported()
        run.typed = databaseName()
        val before = snapshot()
        val script = "Shop.adopt.$provider.sql"
        val text = run.read(script)

        run.put(script, "$text\n-- step 999: one more\nDELETE FROM shop.order_lines;\n")
        assertEquals(1, adopt("--apply"), run.output)
        assertTrue("is not the script" in run.output, run.output)
        run.put(script, text)

        run.change { it.compatibility.first().answer = "breaks" }
        assertEquals(1, adopt("--apply"), run.output)
        assertTrue("[breaks]" in run.output, run.output)
        run.change { it.compatibility.first().answer = "safe" }
        assertEquals(before, snapshot())

        execute(listOf("ALTER TABLE shop.products ADD note varchar(100) NULL"))
        val changed = snapshot()
        assertEquals(1, adopt("--apply"), run.output)
        assertTrue("the database changed since the import" in run.output, run.output)
        assertTrue("column products.note new" in run.output, run.output)
        assertEquals(changed, snapshot())
    }

    @Test
    fun `an import after the schema changed keeps the answers, says what changed and stops for generated code`() {
        imported()
        run.change { report ->
            report.entities.single { it.root == "customers" }.name = "Buyer"
            report.entities.single { it.root == "customers" }.sortBy = listOf("fullName")
            report.table("orders")!!.decision = "skip"
        }
        import()
        run.put("Shop.generated.json", GeneratedRecord(1, run.read()).toJson())
        execute(
            listOf(
                "ALTER TABLE shop.products ADD note varchar(100) NULL",
                "ALTER TABLE shop.customers DROP COLUMN full_name",
            ),
        )

        val again = listOf("db", "import", "--connection", "SHOP_DB", "--module", "Shop") + driverWords + schemaWords
        assertEquals(1, run.command(connectionString(), again + "--dry-run"), run.output)
        assertTrue("nothing is written (--dry-run)" in run.output, run.output)
        assertTrue(!run.path("Shop.changes.md").exists())

        repeat(2) {
            assertEquals(
                1,
                run.command(
                    connectionString(),
                    listOf("db", "import", "--connection", "SHOP_DB", "--module", "Shop") + driverWords + schemaWords,
                ),
                run.output,
            )
            assertTrue("- STOP: column customers.full_name removed" in run.read("Shop.changes.md"), run.read("Shop.changes.md"))
        }

        assertTrue("column products.note new, nullable" in run.read("Shop.changes.md"))
        val report = run.report()
        val buyer = report.entities.single { it.root == "customers" }
        assertEquals("Buyer", buyer.name)
        assertTrue("fullName" !in buyer.sortBy.orEmpty() && buyer.displayField != "fullName")
        assertEquals("skip", report.table("orders")!!.decision)
        ImportModel.build(report)
    }

    private val schemaWords get() = if (provider == "mysql") emptyList() else listOf("--schema", "shop")

    private companion object {
        const val LOST_EVERY = 3
    }
}
