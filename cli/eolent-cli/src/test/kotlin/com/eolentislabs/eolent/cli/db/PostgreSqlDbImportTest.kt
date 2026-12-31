package com.eolentislabs.eolent.cli.db

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.exists
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `eolent db import` on PostgreSQL (`-Peolent.db=postgres:17` or `18`): on the sample schemas of eolent-dotnet, the
 * files that its command wrote for them.
 */
class PostgreSqlDbImportTest {
    @TempDir
    lateinit var folder: Path

    private val run by lazy { DbImportFolder(folder) }

    @BeforeTest
    fun `needs PostgreSQL`() {
        assumeTrue(TestDatabase.image.startsWith("postgres:") && !TestDatabase.windows)
    }

    private fun database(vararg scripts: String): String {
        val name = "db${number.incrementAndGet()}"
        connect(container.jdbcUrl).use { it.createStatement().use { statement -> statement.execute("CREATE DATABASE $name") } }
        val url = "jdbc:postgresql://${container.host}:${container.getMappedPort(PORT)}/$name"
        connect(url).use { connection -> scripts.forEach { script -> execute(connection, resource(script)) } }
        return "$url?user=${container.username}&password=${container.password}"
    }

    private fun connect(url: String): Connection = DriverManager.getConnection(url, container.username, container.password)

    private fun execute(
        connection: Connection,
        sql: String,
    ) = connection.createStatement().use { it.execute(sql) }

    private fun shop() = database("dotnet/sample-shop.postgresql.sql")

    private fun import(
        connection: String,
        vararg words: String,
    ) = assertEquals(0, run.run(connection, "--module", "Shop", *words), run.output)

    // The server's version and the sizes differ from one server to the next; everything else must not.
    private fun comparable(text: String): String =
        text
            .replace(Regex("\"serverVersion\": \"[^\"]*\""), "\"serverVersion\": \"-\"")
            .replace(Regex("\"(bytes|extraBytes)\": \\d+"), "\"$1\": 0")
            .replace(Regex("(?m)^postgresql [0-9.]+,"), "postgresql -,")
            .replace(Regex("\\d+\\.\\d MB"), "- MB")

    private fun assertAsNet(
        expected: String,
        module: String = "Shop",
    ) {
        listOf("json", "md").forEach {
            assertEquals(comparable(resource("dotnet/$expected.import.$it")), comparable(run.read("$module.import.$it")), "$expected.$it")
        }
    }

    @Test
    fun `the sample shop gives the report of the NET tool, and a repeat changes nothing`() {
        val shop = shop()

        import(shop, "--schema", "shop")
        assertAsNet("shop")
        assertScriptsAsNet("shop")
        val first = run.read()
        import(shop, "--schema", "shop")

        assertEquals(first, run.read())
        assertTrue("skipped" in run.output, run.output)
        assertFalse("Jana" in run.everything())
        assertFalse("example.com" in run.everything())
        assertFalse(shop in run.everything())
    }

    @Test
    fun `for a load nothing about adopting the tables is asked or written`() {
        val shop = shop()
        import(shop, "--schema", "shop", "--for-load")
        assertFalse(run.path("Shop.adopt.postgresql.sql").exists())
        assertFalse(run.path("Shop.rollback.postgresql.sql").exists())
        import(shop, "--schema", "shop")
        val adopted = run.read()

        import(shop, "--schema", "shop", "--for-load")

        // The answers live in the JSON file, which is the same.
        assertEquals(adopted, run.read())
        val md = run.read("Shop.import.md")
        assertTrue("Written by `eolent db import --for-load`" in md, md)
        listOf(
            "## Entities",
            "## Left out",
            "## Space",
            "## Grants",
            "## Risks",
            "compatibility.",
            "Identifier:",
            "required without",
        ).forEach {
            assertFalse(it in md, it)
        }
        assertTrue("## Tables" in md && md.endsWith("|\n") && !md.endsWith("\n\n"), md)
        assertTrue("then `eolent load add`" in run.output, run.output)
    }

    @Test
    fun `a Django schema gives the report of the NET tool`() {
        import(database("dotnet/DjangoShape.postgresql.sql"))

        assertAsNet("django")
        assertScriptsAsNet("django")
    }

    @Test
    fun `what is odd in a PostgreSQL schema gives the report of the NET tool`() {
        import(database("edge.postgresql.sql"), "--schema", "Odd Schema")

        assertAsNet("edge")
        assertScriptsAsNet("edge")
    }

    @Test
    fun `a description gives the names that the NET tool gives`() {
        run.put("unused", "")
        folder.resolve("describe.json").toFile().writeText(resource("describe.json"))

        import(shop(), "--schema", "shop", "--describe", "describe.json")

        assertAsNet("described")
    }

    @Test
    fun `the owner's answers survive a repeat as in the NET tool`() {
        val shop = shop()
        run.put("Shop.import.json", resource("answered.input.json"))

        // The schema of the earlier report is read without --schema.
        import(shop)

        assertAsNet("answered")
        val answered = run.read()
        import(shop)
        assertEquals(answered, run.read())
    }

    @Test
    fun `references without a foreign key are asked about and declared as in the NET tool`() {
        val shop = labels()

        import(shop, "--schema", "shop")
        assertAsNet("asked")

        run.put("Shop.import.json", resource("declared.input.json"))
        import(shop)
        assertAsNet("declared")
    }

    private fun assertScriptsAsNet(name: String) {
        listOf("adopt", "rollback").forEach {
            // The expected scripts are of PostgreSQL 18; an older one has no uuidv7.
            val net = resource("dotnet/$name.$it.sql")
            val expected = if (TestDatabase.image.startsWith("postgres:17")) net.replace("uuidv7()", "gen_random_uuid()") else net
            assertEquals(comparable(expected), comparable(run.read("Shop.$it.postgresql.sql")))
        }
    }

    @Test
    fun `a table of an earlier module is a reference across modules`() {
        val shop = shop()
        assertEquals(0, run.run(shop, "--module", "Catalog", "--schema", "shop", "--tables", "categories, products"), run.output)

        import(shop, "--schema", "shop")

        assertAsNet("catalog", "Catalog")
        assertAsNet("earlier")
    }

    @Test
    fun `a foreign key to another unique column is no reference, also across modules`() {
        val shop = shop()
        sql(
            shop,
            "CREATE TABLE shop.countries (id int PRIMARY KEY, code varchar(2) NOT NULL UNIQUE)",
            "CREATE TABLE shop.places (id int PRIMARY KEY, country_id int NOT NULL REFERENCES shop.countries (id), " +
                "country_code varchar(2) NOT NULL REFERENCES shop.countries (code))",
        )
        assertEquals(0, run.run(shop, "--module", "Geo", "--schema", "shop", "--tables", "countries"), run.output)

        import(shop, "--schema", "shop", "--tables", "places")

        val byKey = run.report().column("places", "country_id")
        assertEquals("reference" to "Geo", byKey.use to byKey.references!!.module)
        val byCode = run.report().column("places", "country_code")
        assertEquals("skip" to null, byCode.use to byCode.references)
        assertTrue(byCode.reason!!.startsWith("foreign key to countries: it refers to a column that is not the primary key"), byCode.reason)
    }

    @Test
    fun `a table that is left out takes its entities out until it is back`() {
        val shop = shop()
        import(shop, "--schema", "shop")
        val first = run.read()

        run.change { it.table("products")!!.decision = "skip" }
        import(shop)
        assertTrue(run.report().problems.any { it.startsWith("the entity Product is left out") })

        run.change { it.table("products")!!.decision = "import" }
        import(shop)
        assertEquals(first, run.read())
    }

    @Test
    fun `the import changes nothing in the database`() {
        val shop = shop()
        val before = snapshot(shop)

        import(shop, "--schema", "shop")

        assertEquals(before, snapshot(shop))
    }

    private fun snapshot(url: String): List<String> =
        DriverManager.getConnection(url).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(SNAPSHOT).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
        }

    @Test
    fun `a dry run writes nothing and says what it would write`() {
        import(shop(), "--schema", "shop", "--dry-run", "--json")

        assertFalse(folder.resolve("import").toFile().exists())
        assertTrue("Shop.import.json" in run.output && "planned" in run.output, run.output)
    }

    @Test
    fun `a column of the adoption's name stops the import`() {
        val shop = shop()
        DriverManager.getConnection(shop).use { execute(it, "ALTER TABLE shop.categories ADD eolent_id int") }

        assertEquals(1, run.run(shop, "--module", "Shop", "--schema", "shop"), run.output)
        assertTrue("eolent_id" in run.output, run.output)
        assertFalse(run.path("Shop.import.json").toFile().exists())
    }

    @Test
    fun `a wrong password, a missing schema and a wrong provider are said without the connection string`() {
        val shop = shop()
        val wrong = shop.replace("password=${container.password}", "password=Wr0ng-Secret-Value")

        assertEquals(1, run.run(wrong, "--module", "Shop"), run.output)
        assertFalse("Wr0ng-Secret-Value" in run.everything())
        assertTrue("could not be read" in run.output, run.output)
        assertEquals(1, run.run(shop, "--module", "Shop", "--schema", "nothing"), run.output)
        assertTrue("no schema" in run.output, run.output)
        assertEquals(1, run.run(shop, "--module", "Shop", "--provider", "mysql"), run.output)
    }

    @Test
    fun `a user that may only read some tables gets a report that says what was not read`() {
        val shop = shop()
        DriverManager.getConnection(shop).use {
            execute(it, "CREATE ROLE reader LOGIN PASSWORD 'reader'; GRANT USAGE ON SCHEMA shop TO reader")
        }

        import(shop.substringBefore('?') + "?user=reader&password=reader", "--schema", "shop")

        assertTrue(run.report().problems.any { it == "orders: the rows could not be counted" }, run.report().problems.toString())
    }

    private fun sql(
        connection: String,
        vararg statements: String,
    ) = DriverManager.getConnection(connection).use { open -> statements.forEach { execute(open, it) } }

    private fun problems() = run.report().problems

    @Test
    fun `a reference to a root of an earlier module names the entity over it`() {
        val shop = shop()
        sql(shop, "CREATE TABLE shop.addresses (address_id int PRIMARY KEY, party_id int NOT NULL REFERENCES shop.parties (party_id))")
        val parties = "parties,party_companies,party_customers,party_persons,party_suppliers"
        assertEquals(0, run.run(shop, "--module", "Catalog", "--schema", "shop", "--tables", parties), run.output)
        // An optional part has no entity of its own; it is still the earlier module's table.
        run.change("Catalog") { report ->
            report.entities.removeAll { it.requiredParts == listOf("party_persons") }
            report.entities.single { it.requiredParts == listOf("party_customers") }.optionalParts =
                mutableListOf(ReportPart("party_persons", "kind", "P"))
        }

        import(shop, "--schema", "shop")

        val reference = run.report().column("addresses", "party_id").references!!
        assertEquals("Catalog" to "Party", reference.module to reference.entity)
        assertEquals("imported by the module Catalog", run.report().table("party_persons")!!.reason)

        // A declared reference to the table without an entity names the module; the table cannot be imported again.
        sql(shop, "CREATE TABLE shop.badges (badge_id int PRIMARY KEY, holder int NOT NULL)")
        import(shop, "--schema", "shop")
        run.change { it.column("badges", "holder").declaredReference = ReportDeclaredReference("party_persons", "yes") }
        import(shop)

        val holder = run.report().column("badges", "holder")
        assertEquals("skip", holder.use)
        assertTrue("the module Catalog has no entity over every row of that table" in holder.reason!!, holder.reason)
    }

    @Test
    fun `a description may name a table with its module, and another module's entry is passed over`() {
        val shop = shop()
        // Catalog's entries name a table that both have and one that this schema does not have; the plain entry of
        // categories gives way to Shop's.
        folder.resolve("describe.json").toFile().writeText(
            """{"tables": {"Shop.categories": {"entity": "Kind"}, "categories": {"entity": "Plain"},
               "Catalog.categories": {"entity": "Nothing"}, "Catalog.no_such_table": {"entity": "Nothing"}}}""",
        )

        assertEquals(0, run.run(shop, "--module", "Catalog", "--schema", "shop", "--tables", "products"), run.output)
        import(shop, "--schema", "shop", "--tables", "categories", "--describe", "describe.json")

        val report = folder.resolve("import/Shop.import.json").toFile().readText()
        assertContains(report, "\"Kind\"")
        assertFalse("\"Nothing\"" in report, report)
        assertFalse("\"Plain\"" in report, report)

        folder.resolve("describe.json").toFile().writeText("""{"tables": {"Shpo.categories": {}}}""")
        assertEquals(1, run.run(shop, "--module", "Shop", "--schema", "shop", "--describe", "describe.json"), run.output)
        assertContains(run.output, "no import/Shpo.import.json")
    }

    @Test
    fun `a table described as a part stays with an entity`() {
        val shop = shop()
        listOf(listOf("party_persons"), listOf("party_companies", "party_persons")).forEach { parts ->
            val described = parts.joinToString(", ") { """"$it": {"partOf": {"chosenBy": "kind", "value": "${it[6].uppercase()}"}}""" }
            folder.resolve("describe.json").toFile().writeText("""{"tables": {$described}}""")
            folder.resolve("import").toFile().deleteRecursively()

            val tables = (listOf("parties") + parts).joinToString(",")
            import(shop, "--schema", "shop", "--tables", tables, "--describe", "describe.json")

            val entity = run.report().entities.single()
            assertEquals(Triple("Party", "parties", false), Triple(entity.name, entity.root, entity.rootOnly))
            assertEquals(emptyList(), entity.requiredParts)
            assertEquals(parts, entity.optionalParts.map { it.table })
            assertTrue(entity.optionalParts.all { it.value != null })
        }
    }

    @Test
    fun `a table that --tables leaves out keeps the owner's answers`() {
        val shop = shop()
        import(shop, "--schema", "shop")
        run.change { report ->
            report.column("products", "sku").use = "skip"
            report.column("products", "name").property = "title"
            report.column("products", "name").required!!.answer = "request"
        }
        import(shop, "--tables", "categories")
        import(shop, "--tables", "categories")

        import(shop, "--tables", "categories,products")

        val report = run.report()
        assertEquals("import", report.table("products")!!.decision)
        assertEquals("skip", report.column("products", "sku").use)
        assertEquals("title", report.column("products", "name").property)
        assertEquals("request", report.column("products", "name").required!!.answer)
    }

    @Test
    fun `tables whose keys refer to each other are reported`() {
        val database = database()
        sql(
            database,
            "CREATE TABLE a_side (id int PRIMARY KEY)",
            "CREATE TABLE b_side (id int PRIMARY KEY REFERENCES a_side (id))",
            "ALTER TABLE a_side ADD FOREIGN KEY (id) REFERENCES b_side (id)",
            "CREATE TABLE c_below (id int PRIMARY KEY REFERENCES b_side (id))",
            "CREATE TABLE d_note (id int PRIMARY KEY, a_id int NOT NULL REFERENCES a_side (id))",
        )

        import(database)

        val problem = problems().single()
        assertTrue(problem.startsWith("a_side and b_side: their primary keys refer to each other"), problem)
        assertTrue("c_below" in problem, problem)
        assertEquals(listOf("d_note"), run.report().entities.map { it.root })
        assertEquals("skip", run.report().column("d_note", "a_id").use)

        run.change { report -> report.tables.filter { it.table != "d_note" }.forEach { it.decision = "skip" } }
        import(database)
        assertEquals(emptyList(), problems())
    }

    @Test
    fun `what the database decides cannot be answered otherwise`() {
        val database = database()
        sql(
            database,
            "CREATE TABLE things (id int PRIMARY KEY, price int NOT NULL, seq int GENERATED ALWAYS AS IDENTITY, " +
                "total int GENERATED ALWAYS AS (price * 2) STORED)",
        )
        import(database)
        val first = run.read()

        listOf("total" to "field", "seq" to "field", "id" to "skip", "id" to "field").forEach { (column, use) ->
            run.change { it.column("things", column).use = use }
            val edited = run.read()

            assertEquals(1, run.run(database, "--module", "Shop"), run.output)

            assertTrue("things.$column" in run.output, run.output)
            assertEquals(edited, run.read())
            run.put("Shop.import.json", first)
        }
    }

    @Test
    fun `only a B-tree index over every row makes a column one that a list can be ordered by`() {
        val shop = shop()
        sql(
            shop,
            "CREATE INDEX products_name_hash ON shop.products USING hash (name)",
            "CREATE INDEX products_added_brin ON shop.products USING brin (added_on)",
        )

        import(shop, "--schema", "shop")
        val before =
            run
                .report()
                .table("products")!!
                .indexed
                .orEmpty()

        assertTrue("name" !in before && "added_on" !in before, before.toString())

        sql(shop, "CREATE INDEX products_name_btree ON shop.products (name)")
        import(shop)

        assertTrue(
            "name" in
                run
                    .report()
                    .table("products")!!
                    .indexed
                    .orEmpty(),
        )
    }

    @Test
    fun `an index of the adoption's name on another column does not make eolent_id the adoption's`() {
        val shop = shop()
        sql(
            shop,
            "ALTER TABLE shop.categories ADD eolent_id uuid",
            "CREATE UNIQUE INDEX categories_eolent_id_uq ON shop.categories (name)",
        )

        assertEquals(1, run.run(shop, "--module", "Shop", "--schema", "shop"), run.output)

        assertTrue("no mark of this adoption" in run.output, run.output)
    }

    @Test
    fun `rows hidden by row-level security are said to be missing`() {
        val shop = labels()
        // A role is of the whole server, so each run has its own.
        val reader = "reader_${number.incrementAndGet()}"
        sql(
            shop,
            "CREATE ROLE $reader LOGIN PASSWORD 'reader'",
            "ALTER TABLE shop.categories ENABLE ROW LEVEL SECURITY",
            "CREATE POLICY one ON shop.categories USING (category_id = 1)",
            "GRANT USAGE ON SCHEMA shop TO $reader",
            "GRANT SELECT ON ALL TABLES IN SCHEMA shop TO $reader",
        )
        val limited = shop.substringBefore('?') + "?user=$reader&password=reader"

        import(limited, "--schema", "shop")

        val hidden = { problems().filter { "row-level security" in it } }
        assertTrue(hidden().single().startsWith("categories:"), problems().toString())
        val own = "Row-level security on categories limits the application's own database user"
        assertTrue(run.report().risks.any { it.startsWith(own) })
        assertFalse(run.report().table("categories")!!.rowsExact)
        assertTrue(run.report().table("products")!!.rowsExact)
        // A hidden category would look like a missing one, so the rows that name none are not counted.
        assertNull(asked("category_id")!!.rowsWithoutTarget)
        val uncounted = "labels.category_id: row-level security may hide rows of categories"
        assertTrue(run.report().risks.any { it.startsWith(uncounted) }, run.report().risks.toString())
        run.change { it.table("categories")!!.decision = "skip" }
        import(limited)
        assertEquals(emptyList(), hidden())

        // Hidden rows that refer to a category would be missing from the count.
        sql(shop, "ALTER TABLE shop.categories DISABLE ROW LEVEL SECURITY", "ALTER TABLE shop.labels ENABLE ROW LEVEL SECURITY")
        folder.resolve("import").toFile().deleteRecursively()
        import(limited, "--schema", "shop")
        assertNull(asked("category_id")!!.rowsWithoutTarget)
        val low = "labels.category_id: row-level security may hide rows of labels"
        assertTrue(run.report().risks.any { it.startsWith(low) }, run.report().risks.toString())

        // The owner of the tables sees every row.
        folder.resolve("import").toFile().deleteRecursively()
        import(shop, "--schema", "shop")
        assertEquals(emptyList(), hidden())
    }

    // A table that keeps a category's key twice without a foreign key; one row names no category.
    private fun labels(): String {
        val shop = shop()
        sql(shop, *resource("labels.postgresql.sql").lines().filter { it.isNotBlank() && !it.startsWith("--") }.toTypedArray())
        return shop
    }

    private fun asked(column: String) = run.report().column("labels", column).declaredReference

    @Test
    fun `a reference without a foreign key is asked about and holds only after a yes`() {
        val shop = labels()

        import(shop, "--schema", "shop")

        val column = run.report().column("labels", "category_id")
        assertEquals("field", column.use)
        assertNull(column.references)
        assertEquals("categories" to null, column.declaredReference!!.table to column.declaredReference!!.answer)
        assertEquals(1L, column.declaredReference!!.rowsWithoutTarget)
        assertNull(asked("main"))
        assertTrue("does it hold the key of a row of `categories`" in run.read("Shop.import.md"))

        run.change { report ->
            report.column("labels", "category_id").declaredReference!!.answer = "yes"
            report.column("labels", "main").declaredReference = ReportDeclaredReference("categories", "yes")
        }
        import(shop)

        listOf("category_id" to "categoryId", "main" to "mainId").forEach { (name, property) ->
            val declared = run.report().column("labels", name)
            assertEquals(listOf("reference", property, "guid"), listOf(declared.use, declared.property, declared.type))
            assertEquals("categories", declared.references!!.table)
            assertEquals(1L, declared.declaredReference!!.rowsWithoutTarget)
        }
        assertFalse("does it hold the key" in run.read("Shop.import.md"))
        assertTrue("declared, not held by the database; rows without a target: 1" in run.read("Shop.import.md"))
        val written = run.read()
        import(shop)
        assertEquals(written, run.read())

        run.change { it.column("labels", "category_id").declaredReference!!.answer = "no" }
        import(shop)
        val refused = run.report().column("labels", "category_id")
        assertEquals(listOf("field", "categoryId", "int"), listOf(refused.use, refused.property, refused.type))
        assertNull(refused.references)
        assertEquals("no", refused.declaredReference!!.answer)
    }

    @Test
    fun `a skipped table takes the references to it and gives them back`() {
        val shop = labels()
        import(shop, "--schema", "shop")
        run.change { report ->
            report.column("labels", "category_id").declaredReference!!.answer = "yes"
            report.column("products", "category_id").property = "group"
        }
        import(shop)

        run.change { it.table("categories")!!.decision = "skip" }
        import(shop)

        listOf("labels" to "the reference to categories is declared", "products" to "foreign key to categories:").forEach {
            val column = run.report().column(it.first, "category_id")
            assertEquals("skip", column.use)
            assertTrue(column.reason!!.startsWith(it.second), column.reason)
            assertNull(column.references)
        }
        assertEquals("yes", asked("category_id")!!.answer)
        import(shop)
        assertEquals("skip", run.report().column("labels", "category_id").use)

        run.change { it.table("categories")!!.decision = "import" }
        import(shop)

        listOf("labels" to "categoryId", "products" to "group").forEach { (table, property) ->
            val column = run.report().column(table, "category_id")
            assertEquals(listOf("reference", property), listOf(column.use, column.property))
            assertEquals("categories", column.references!!.table)
        }
    }

    @Test
    fun `a declared reference to a table of an earlier module names its entity`() {
        val shop = labels()
        assertEquals(0, run.run(shop, "--module", "Catalog", "--schema", "shop", "--tables", "categories"), run.output)

        import(shop, "--schema", "shop")
        run.change { it.column("labels", "category_id").declaredReference!!.answer = "yes" }
        import(shop)

        val reference = run.report().column("labels", "category_id").references!!
        assertEquals(listOf("categories", "Catalog", "Category"), listOf(reference.table, reference.module, reference.entity))
    }

    @Test
    fun `a declared reference to a table without a key of one column leaves the column out`() {
        val shop = labels()
        sql(shop, "CREATE TABLE shop.nokey (code int)", "CREATE TABLE shop.pairs (a int, b int, PRIMARY KEY (a, b))")
        import(shop, "--schema", "shop")

        listOf("nokey", "pairs").forEach { target ->
            run.change { it.column("labels", "main").declaredReference = ReportDeclaredReference(target, "yes") }
            import(shop, "--schema", "shop")

            val column = run.report().column("labels", "main")
            assertEquals(
                Triple("skip", "yes", null),
                Triple(column.use, column.declaredReference!!.answer, column.declaredReference!!.rowsWithoutTarget),
            )
            assertTrue(column.reason!!.startsWith("the reference to $target is declared, but"), column.reason)
        }
    }

    @Test
    fun `a declaration that cannot hold is refused`() {
        val shop = labels()
        import(shop, "--schema", "shop")
        val first = run.read()

        listOf(
            Triple("code", "categories", "does not fit the key"),
            Triple("main", "nothing", "which the schema does not have"),
            Triple("id", "categories", "cannot hold a declared reference"),
        ).forEach { (column, target, why) ->
            run.change { it.column("labels", column).declaredReference = ReportDeclaredReference(target, "yes") }

            assertEquals(1, run.run(shop, "--module", "Shop"), run.output)

            assertTrue("labels.$column" in run.output && why in run.output, run.output)
            run.put("Shop.import.json", first)
        }
    }

    @Test
    fun `what could not be read of a table that is left out does not block`() {
        val shop = shop()
        val reader = "reader_${number.incrementAndGet()}"
        sql(
            shop,
            "CREATE ROLE $reader LOGIN PASSWORD 'reader'",
            "GRANT USAGE ON SCHEMA shop TO $reader",
            "GRANT SELECT ON ALL TABLES IN SCHEMA shop TO $reader",
            "REVOKE SELECT ON shop.products FROM $reader",
        )
        val limited = shop.substringBefore('?') + "?user=$reader&password=reader"
        import(limited, "--schema", "shop")
        assertTrue(problems().any { it.startsWith("products") }, problems().toString())

        run.change { it.table("products")!!.decision = "skip" }
        import(limited)

        assertFalse(problems().any { it.startsWith("products") }, problems().toString())
    }

    private companion object {
        const val PORT = 5432
        val number = AtomicInteger()
        val container: PostgreSQLContainer by lazy { PostgreSQLContainer(TestDatabase.image).also { it.start() } }

        const val SNAPSHOT =
            "SELECT concat(table_schema, '.', table_name, '.', column_name, ' ', data_type, ' ', is_nullable, ' ', column_default) " +
                "FROM information_schema.columns WHERE table_schema NOT IN ('pg_catalog', 'information_schema') " +
                "UNION ALL SELECT indexdef FROM pg_indexes WHERE schemaname NOT IN ('pg_catalog', 'information_schema') " +
                "UNION ALL SELECT concat(conrelid::regclass, ' ', conname) FROM pg_constraint WHERE connamespace = 'shop'::regnamespace " +
                "UNION ALL SELECT concat(relname, ' ', n_tup_ins, ' ', n_tup_upd, ' ', n_tup_del) FROM pg_stat_user_tables ORDER BY 1"
    }
}
