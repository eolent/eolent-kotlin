package com.eolentislabs.eolent.cli.db

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        val first = run.read()
        import(shop, "--schema", "shop")

        assertEquals(first, run.read())
        assertTrue("skipped" in run.output, run.output)
        assertFalse("Jana" in run.everything())
        assertFalse("example.com" in run.everything())
        assertFalse(shop in run.everything())
    }

    @Test
    fun `a Django schema gives the report of the NET tool`() {
        import(database("dotnet/DjangoShape.postgresql.sql"))

        assertAsNet("django")
    }

    @Test
    fun `what is odd in a PostgreSQL schema gives the report of the NET tool`() {
        import(database("edge.postgresql.sql"), "--schema", "Odd Schema")

        assertAsNet("edge")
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
    fun `a table of an earlier module is a reference across modules`() {
        val shop = shop()
        assertEquals(0, run.run(shop, "--module", "Catalog", "--schema", "shop", "--tables", "categories, products"), run.output)

        import(shop, "--schema", "shop")

        assertAsNet("catalog", "Catalog")
        assertAsNet("earlier")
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
