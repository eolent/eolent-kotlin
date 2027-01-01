package com.eolentislabs.eolent.cli.db

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.mysql.MySQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `eolent db import` on MySQL (`-Peolent.db=mysql:8.4` or `mysql:9.7`), with the driver given as `--driver`. */
class MySqlDbImportTest {
    @TempDir
    lateinit var folder: Path

    private val run by lazy { DbImportFolder(folder) }

    private val driver by lazy { mysqlDriver() }

    @BeforeTest
    fun `needs MySQL`() {
        assumeTrue(TestDatabase.image.startsWith("mysql:") && !TestDatabase.windows)
    }

    private fun server(database: String = "") =
        "jdbc:mysql://${container.host}:${container.getMappedPort(PORT)}/$database?allowPublicKeyRetrieval=true&useSSL=false"

    private fun execute(
        database: String,
        sql: String,
    ) = DriverManager
        .getConnection(server(database) + "&allowMultiQueries=true", "root", container.password)
        .use { connection -> connection.createStatement().use { it.execute(sql) } }

    /** A new database [name] with [script], and the connection string of it. */
    private fun database(
        name: String,
        script: String,
    ): String {
        execute("", "DROP DATABASE IF EXISTS $name; CREATE DATABASE $name")
        execute(name, resource(script))
        return server(name) + "&user=root&password=${container.password}"
    }

    private fun shop() = database("shop", "sample-shop.mysql.sql")

    private fun legacy() = database("legacy", "quirks.mysql.sql")

    private fun import(
        connection: String,
        vararg words: String,
    ) = assertEquals(0, run.run(connection, "--module", "Shop", "--driver", driver.toString(), *words), run.output)

    // What a report decides about each column, to compare two reports of the same tables.
    private fun decisions(report: ImportReport): List<String> =
        report.entities.map { "${it.name}:${it.root}:${it.requiredParts}:${it.displayField}:${it.rootOnly}" } +
            report.tables.flatMap { table ->
                table.columns.map { column ->
                    "${table.table}.${column.column}:${column.use}:${column.property}:${column.type}:" +
                        "${column.codes?.map { it.value }}:${column.references?.table}:${column.required != null}:" +
                        "${column.timestamp?.role}"
                } + "${table.table}:${table.decision}:${table.reason}:${table.adoption?.identifier}:${table.rowsWithoutPart}"
            }

    @Test
    fun `the sample shop gives the same entities and fields as on PostgreSQL`() {
        val shop = shop()

        import(shop)

        val report = run.report()
        assertEquals("mysql" to "shop", report.database to report.schema)
        assertEquals(decisions(ReportJson.read(resource("dotnet/shop.import.json"), "shop")), decisions(report))
        assertEquals("add", report.table("orders")!!.adoption!!.version)
        assertTrue("CREATE DATABASE IF NOT EXISTS eolent;" in report.grants)
        assertTrue("GRANT SELECT ON `shop`.`parties` TO 'eolent_app'@'%';" in report.grants)
        assertFalse("Jana" in run.everything())
        assertFalse("example.com" in run.everything())
        assertFalse(container.password + "\"" in run.everything())
        val first = run.read()
        import(shop)
        assertEquals(first, run.read())
    }

    @Test
    fun `the import changes nothing in the database`() {
        val shop = shop()
        val before = snapshot()

        import(shop)

        assertEquals(before, snapshot())
    }

    private fun snapshot(): List<String> =
        DriverManager.getConnection(server("shop"), "root", container.password).use { connection ->
            connection.createStatement().use { statement ->
                SNAPSHOT.flatMap { sql ->
                    statement.executeQuery(sql).use { rows ->
                        buildList { while (rows.next()) add((1..rows.metaData.columnCount).joinToString { rows.getString(it).orEmpty() }) }
                    }
                }
            }
        }

    @Test
    fun `what only MySQL does is read and said`() {
        val legacy = legacy()

        import(legacy)

        val report = run.report()

        fun column(name: String) = report.column("app_accounts", name)

        assertEquals("bool" to "bool", column("active").type to column("verified").type)
        assertEquals("int", column("level").type)
        assertTrue("other numbers" in column("level").reason.orEmpty())
        assertEquals("long" to "long", column("visits").type to column("big_total").type)
        assertEquals("skip", column("huge_total").use)
        assertEquals(listOf("free", "paid", "it's"), column("plan").codes!!.map { it.value })
        assertEquals("skip", column("channels").use)
        assertTrue("zero dates" in column("born_on").reason.orEmpty())
        assertNotNull(column("seen_at").zone)
        assertNull(column("stamped_at").zone)
        assertEquals("readOnly", column("updated_at").use)
        assertEquals("readOnly", column("full_login").use)
        assertEquals("secret", column("api_token").use)
        assertEquals("reuse:updated_at", report.table("app_accounts")!!.adoption!!.version)

        val devices = report.table("app_devices")!!
        assertEquals("guid" to "key", devices.key!!.type to devices.adoption!!.identifier)
        assertEquals(listOf("app_devices_kind"), devices.triggers)
        assertEquals(listOf("phone", "tablet"), report.column("app_devices", "kind").codes!!.map { it.value })
        assertEquals("app_accounts", report.column("app_devices", "account_id").references!!.table)
        assertEquals("MyISAM", report.table("app_messages")!!.engine)
        assertTrue("id" in report.table("app_accounts")!!.indexed.orEmpty())
        assertEquals("no primary key", report.table("app_visits")!!.reason)
        assertEquals("a view", report.table("app_active")!!.reason)
        assertEquals(listOf("Tag", "Account", "Device", "Message", "Tag2"), report.entities.map { it.name })

        assertTrue(report.problems.any { it.startsWith("app_accounts.born_on holds zero dates") })
        listOf(
            "In MySQL a schema is a database",
            "app_messages (MyISAM)",
            "yes/no and are shown so where every row holds 0 or 1: app_accounts.active, app_accounts.verified.",
            "app_accounts.visits",
            "enum column",
            "app_accounts.seen_at",
            "without regard to case",
            "app_visits",
            "differ only in upper and lower case",
            "starts with `app_`",
            "declares no foreign key, so it is shown as the other application's number and not as a link: app_messages.account_id.",
        ).forEach { sentence -> assertTrue(report.risks.any { sentence in it }, sentence) }
        assertFalse("secret message text" in run.everything())
    }

    @Test
    fun `a MyISAM table is never switched to writing`() {
        val legacy = legacy()
        import(legacy)
        run.change { report ->
            report.entities.single { it.name == "Message" }.writing = ReportWriting(true, "no", "yes")
            listOf("account_id", "body").forEach { report.column("app_messages", it).required!!.answer = "request" }
        }

        import(legacy)

        val report = run.report()
        assertTrue(
            report.problems.any { it.startsWith("writing cannot be switched on for Message") && "MyISAM" in it },
            report.problems.toString(),
        )
        assertTrue("GRANT SELECT ON `legacy`.`app_messages` TO 'eolent_app'@'%';" in report.grants)
    }

    @Test
    fun `a partitioned table is skipped, and columns of the adoption are told by their mark`() {
        val shop = shop()
        execute(
            "shop",
            "CREATE TABLE logs (id int PRIMARY KEY) PARTITION BY HASH (id) PARTITIONS 2; " +
                "ALTER TABLE categories ADD eolent_id binary(16) COMMENT '${AdoptionMarks.COMMENT}Shop', " +
                "ADD eolent_version timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) " +
                "COMMENT '${AdoptionMarks.COMMENT}Shop'",
        )

        import(shop)

        assertEquals("a partitioned table", run.report().table("logs")!!.reason)
        val adoption = run.report().table("categories")!!.adoption!!
        assertEquals("add" to "add", adoption.identifier to adoption.version)

        execute("shop", "ALTER TABLE products ADD eolent_version int")
        assertEquals(1, run.run(shop, "--module", "Shop", "--driver", driver.toString()), run.output)
        assertTrue("eolent_version" in run.output, run.output)
    }

    @Test
    fun `a user that may only read is told that triggers may be missing`() {
        legacy()
        execute("", "CREATE USER IF NOT EXISTS 'reader'@'%' IDENTIFIED BY 'reader'; GRANT SELECT ON legacy.* TO 'reader'@'%'")

        import(server("legacy") + "&user=reader&password=reader")

        val report = run.report()
        assertTrue(report.problems.any { it.startsWith("triggers may be missing") }, report.problems.toString())
        assertNull(report.table("app_devices")!!.triggers)
    }

    @Test
    fun `the driver of a built application is found without --driver`() {
        val shop = shop()
        val jar = folder.resolve("build/libs/app.jar")
        jar.parent.createDirectories()
        ZipOutputStream(jar.outputStream()).use {
            it.putNextEntry(ZipEntry("BOOT-INF/lib/mysql-connector-j-9.0.0.jar"))
            Files.copy(driver, it)
            it.closeEntry()
        }

        assertEquals(0, run.run(shop, "--module", "Shop"), run.output)
        assertEquals("mysql", run.report().database)
    }

    @Test
    fun `a wrong password and a missing database are said without the connection string`() {
        val shop = shop()

        assertEquals(
            1,
            run.run(
                shop.replace("password=${container.password}", "password=Wr0ng-Secret-Value"),
                "--module",
                "Shop",
                "--driver",
                driver.toString(),
            ),
        )
        assertFalse("Wr0ng-Secret-Value" in run.everything())
        assertEquals(1, run.run(shop, "--module", "Shop", "--driver", driver.toString(), "--schema", "nothing"), run.output)
        assertTrue("no database" in run.output, run.output)
    }

    private fun sql(vararg statements: String) = statements.forEach { execute("shop", it) }

    @Test
    fun `a reference to a root of an earlier module names the entity over it`() {
        val shop = shop()
        sql(
            "CREATE TABLE addresses (address_id int PRIMARY KEY, party_id int NOT NULL, " +
                "FOREIGN KEY (party_id) REFERENCES parties (party_id))",
        )
        val parties = "parties,party_companies,party_customers,party_persons,party_suppliers"
        assertEquals(0, run.run(shop, "--module", "Catalog", "--driver", driver.toString(), "--tables", parties), run.output)
        run.change("Catalog") { report ->
            report.entities.removeAll { it.requiredParts == listOf("party_persons") }
            report.entities.single { it.requiredParts == listOf("party_customers") }.optionalParts =
                mutableListOf(ReportPart("party_persons", "kind", "P"))
        }

        import(shop)

        val reference = run.report().column("addresses", "party_id").references!!
        assertEquals("Catalog" to "Party", reference.module to reference.entity)
        assertEquals("imported by the module Catalog", run.report().table("party_persons")!!.reason)
    }

    @Test
    fun `a table described as a part stays with an entity`() {
        val shop = shop()
        listOf(listOf("party_persons"), listOf("party_companies", "party_persons")).forEach { parts ->
            val described = parts.joinToString(", ") { """"$it": {"partOf": {"chosenBy": "kind", "value": "${it[6].uppercase()}"}}""" }
            folder.resolve("describe.json").toFile().writeText("""{"tables": {$described}}""")
            folder.resolve("import").toFile().deleteRecursively()

            import(shop, "--tables", (listOf("parties") + parts).joinToString(","), "--describe", "describe.json")

            val entity = run.report().entities.single()
            assertEquals(Triple("Party", "parties", false), Triple(entity.name, entity.root, entity.rootOnly))
            assertEquals(parts, entity.optionalParts.map { it.table })
        }
    }

    @Test
    fun `a table that --tables leaves out keeps the owner's answers`() {
        val shop = shop()
        import(shop)
        run.change { report ->
            report.column("products", "sku").use = "skip"
            report.column("products", "name").property = "title"
        }
        import(shop, "--tables", "categories")

        import(shop, "--tables", "categories,products")

        assertEquals("skip", run.report().column("products", "sku").use)
        assertEquals("title", run.report().column("products", "name").property)
    }

    @Test
    fun `tables whose keys refer to each other are reported`() {
        val database = database("legacy", "quirks.mysql.sql").also { execute("", "DROP DATABASE legacy; CREATE DATABASE legacy") }
        listOf(
            "CREATE TABLE a_side (id int PRIMARY KEY)",
            "CREATE TABLE b_side (id int PRIMARY KEY, FOREIGN KEY (id) REFERENCES a_side (id))",
            "ALTER TABLE a_side ADD FOREIGN KEY (id) REFERENCES b_side (id)",
        ).forEach { execute("legacy", it) }

        import(database)

        val problem = run.report().problems.single()
        assertTrue(problem.startsWith("a_side and b_side: their primary keys refer to each other"), problem)
        assertEquals(emptyList(), run.report().entities.map { it.root })
    }

    @Test
    fun `what the database decides cannot be answered otherwise`() {
        val shop = shop()
        sql(
            "CREATE TABLE things (id int PRIMARY KEY, price int NOT NULL, seq int AUTO_INCREMENT UNIQUE, " +
                "total int GENERATED ALWAYS AS (price * 2) STORED)",
        )
        import(shop)
        val first = run.read()

        listOf("total" to "field", "seq" to "field", "id" to "skip", "id" to "field").forEach { (column, use) ->
            run.change { it.column("things", column).use = use }
            val edited = run.read()

            assertEquals(1, run.run(shop, "--module", "Shop", "--driver", driver.toString()), run.output)

            assertTrue("things.$column" in run.output, run.output)
            assertEquals(edited, run.read())
            run.put("Shop.import.json", first)
        }
    }

    @Test
    fun `an index of the adoption's name on another column does not make eolent_id the adoption's`() {
        val shop = shop()
        sql("ALTER TABLE categories ADD eolent_id binary(16)", "CREATE UNIQUE INDEX categories_eolent_id_uq ON categories (name)")

        assertEquals(1, run.run(shop, "--module", "Shop", "--driver", driver.toString()), run.output)

        assertTrue("no mark of this adoption" in run.output, run.output)
    }

    @Test
    fun `the report names the driver that was loaded, without its folder`() {
        val shop = shop()
        import(shop)

        val jar = driver.fileName.toString()
        assertEquals(jar, run.report().driver)
        assertTrue("(driver `$jar`)" in run.read("Shop.import.md"))
        assertFalse(driver.parent.toString() in run.read() + run.read("Shop.import.md"))
    }

    @Test
    fun `a reference without a foreign key is asked about, counted, and follows its table`() {
        val shop = shop()
        sql(
            "CREATE TABLE labels (id int PRIMARY KEY, category_id int NOT NULL)",
            "INSERT INTO labels SELECT 1, MIN(category_id) FROM categories",
            "INSERT INTO labels VALUES (2, 999999)",
        )
        import(shop)
        val asked = run.report().column("labels", "category_id")
        assertEquals("field" to "categories", asked.use to asked.declaredReference!!.table)
        assertEquals(1L, asked.declaredReference!!.rowsWithoutTarget)

        run.change { it.column("labels", "category_id").declaredReference!!.answer = "yes" }
        import(shop)
        assertEquals("reference", run.report().column("labels", "category_id").use)

        run.change { it.table("categories")!!.decision = "skip" }
        import(shop)
        assertEquals("skip", run.report().column("labels", "category_id").use)
        assertEquals("skip", run.report().column("products", "category_id").use)

        run.change { it.table("categories")!!.decision = "import" }
        import(shop)
        assertEquals("reference", run.report().column("labels", "category_id").use)
        assertEquals("reference", run.report().column("products", "category_id").use)
    }

    @Test
    fun `an enum of a column that names a person does not list its values`() {
        val shop = shop()
        sql("CREATE TABLE tickets (id int PRIMARY KEY, assigned_to enum('jdoe','asmith') DEFAULT 'jdoe', state enum('open','shut'))")

        import(shop)

        val person = run.report().column("tickets", "assigned_to")
        assertNull(person.codes)
        assertEquals("enum", person.databaseType)
        assertEquals(
            listOf("open", "shut"),
            run
                .report()
                .column("tickets", "state")
                .codes!!
                .map { it.value },
        )
        val written = run.read() + run.read("Shop.import.md")
        assertFalse("jdoe" in written || "asmith" in written)
    }

    private companion object {
        const val PORT = 3306
        val container: MySQLContainer by lazy { MySQLContainer(TestDatabase.image).also { it.start() } }

        val SNAPSHOT =
            listOf(
                "SELECT table_name, column_name, column_type, is_nullable, column_default, column_comment " +
                    "FROM information_schema.columns WHERE table_schema = 'shop' ORDER BY 1, 2",
                "SELECT table_name, index_name, column_name FROM information_schema.statistics " +
                    "WHERE table_schema = 'shop' ORDER BY 1, 2, 3",
                "CHECKSUM TABLE categories, products, customers, orders, order_lines, parties",
            )
    }
}
