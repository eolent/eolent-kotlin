package com.eolentislabs.eolent.cli.db

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A resource of the test folder db-import. */
internal fun resource(name: String): String =
    checkNotNull(DbReaderTest::class.java.getResource("/db-import/$name")) { "no resource $name" }.readText()

/** The database of this run: -Peolent.db, as the data contracts take it. */
internal object TestDatabase {
    val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"

    // The Windows runners run no Linux containers.
    val windows: Boolean = System.getProperty("os.name").startsWith("Windows")

    fun runs(prefix: String): Boolean = image.startsWith("$prefix:") && !windows
}

/** Opening and reading a schema, without the report. The database tests run on the image of `-Peolent.db`. */
class DbReaderTest {
    @TempDir
    lateinit var folder: Path

    @Test
    fun `a message never holds a secret or the address of the connection string`() {
        listOf(
            Triple("jdbc:postgresql://db.example.com/shop?user=shop&password=p%3Bq%3Dr", "login p;q=r at db.example.com", "p;q=r"),
            Triple("jdbc:mysql://shop:7x@db.example.com:3306/shop", "refused: 7x at db.example.com:3306", "7x"),
            Triple("jdbc:mysql://db.example.com/shop?password=longer-secret", "db.example.com: LONGER-SECRET", "LONGER-SECRET"),
            Triple("not a connection string;longer-secret", "refused: longer-secret at db.example.com;", "longer-secret"),
        ).forEach { (connection, message, secret) ->
            val text = DbConnections.scrub(message, connection)

            assertFalse(secret in text, text)
            assertTrue("***" in text, text)
            if (connection.startsWith("jdbc:")) assertFalse("db.example.com" in text, text)
        }
    }

    @Test
    fun `a short password goes also from a string that is no URL`() {
        listOf(
            "not a connection string;password=7x",
            "password=\"7x",
            "junk password=7x host=db",
            "password = '7x';junk",
            "postgresql://shop:7x@db.example.com/shop",
            "jdbc:postgresql:junk?pwd=7x",
            "jdbc:mysql:shop:7x@db",
        ).forEach { connection ->
            val text = DbConnections.scrub("refused: 7x, key97x", connection)

            assertFalse("7x" in text, "$connection: $text")
        }
    }

    @Test
    fun `a short host, user or database is removed as a whole word`() {
        val text = "no entry for host db, user \"al\", database s1 (db:5432): all details"

        listOf(
            "jdbc:postgresql://db:5432/s1?user=al",
            "jdbc:mysql://al:x@db:5432/s1",
        ).forEach { connection ->
            assertEquals("no entry for host ***, user \"***\", database *** (***): all details", DbConnections.scrub(text, connection))
        }
    }

    @Test
    fun `the command's own words keep the name of the database, unless it is also a password`() {
        val url = "jdbc:mysql://db.example.com/shop?user=al&password=longer-secret"

        assertEquals(
            "import/Shop.changes.md of shop at *** with ***",
            DbConnections.scrub("import/Shop.changes.md of shop at db.example.com with longer-secret", url, keepDatabase = true),
        )
        val same = "jdbc:mysql://db.example.com/longer-secret?user=al&password=longer-secret"
        assertEquals("refused: ***", DbConnections.scrub("refused: longer-secret", same, keepDatabase = true))
    }

    @Test
    fun `a user of the database's name is taken out of the command's own words`() {
        listOf(
            "jdbc:postgresql://db.example.com/shop?user=shop&password=longer-secret",
            "jdbc:mysql://shop:longer-secret@db.example.com/shop",
        ).forEach { url ->
            assertEquals("refused: ***", DbConnections.scrub("refused: shop", url, keepDatabase = true))
        }
    }

    @Test
    fun `a column that says who did something is not read for codes`() {
        listOf(
            "owner",
            "OwnerId",
            "created_by",
            "createdby",
            "UpdatedBy",
            "assigned_to",
            "assignee",
            "sales_rep",
            "agent",
            "approver",
            "author",
            "operator",
        ).forEach { assertTrue(Sensitive.looksPersonalOrSecret(it), it) }
        listOf("status", "kind", "type", "currency", "priority").forEach { assertFalse(Sensitive.looksPersonalOrSecret(it), it) }
    }

    @Test
    fun `a MySQL check and a list check give codes`() {
        val table = DbTable("t")
        val column = DbColumn("status", "varchar(10)", "varchar")
        table.checks += DbCheck("c", "(`status` in ('paid','new'))", listOf("status"))

        assertEquals(listOf("new", "paid"), SchemaReader.codesOfCheck(table, column))

        table.checks.clear()
        table.checks += DbCheck("c", "(`status` <> 'no')", listOf("status"))
        assertNull(SchemaReader.codesOfCheck(table, column))
    }

    @Test
    fun `the MySQL driver is found in a built application, and nowhere else it is said how to get it`() {
        val missing = assertFailsWith<ImportException> { DbConnections.find(folder) }
        assertTrue("--driver" in missing.message.orEmpty())

        val jar = folder.resolve("app/build/libs/app.jar")
        jar.parent.createDirectories()
        ZipOutputStream(jar.outputStream()).use {
            it.putNextEntry(ZipEntry("BOOT-INF/lib/mysql-connector-j-9.0.0.jar"))
            it.closeEntry()
        }
        Files.writeString(jar.resolveSibling("broken.jar"), "not a zip")

        assertEquals(jar, DbConnections.find(folder))
    }

    @Test
    fun `PostgreSQL is read with its keys, references, codes and counts`() {
        assumeTrue(TestDatabase.runs("postgres"))
        PostgreSQLContainer(TestDatabase.image).use { container ->
            container.start()
            execute(container.jdbcUrl, container.username, container.password, resource("dotnet/sample-shop.postgresql.sql"))

            val schema =
                DbConnections.open(
                    DbKind.POSTGRESQL,
                    container.jdbcUrl + credentials('&', container.username, container.password),
                    folder,
                    null,
                ) {
                    PostgreSqlSchemaReader(it, "shop").read()
                }!!

            assertShop(schema)
        }
    }

    @Test
    fun `MySQL is read with its keys, references, codes and counts, with the driver given`() {
        assumeTrue(TestDatabase.runs("mysql"))
        MySQLContainer(TestDatabase.image).withDatabaseName("shop").use { container ->
            container.start()
            execute(container.jdbcUrl + "?allowMultiQueries=true", "root", container.password, resource("sample-shop.mysql.sql"))

            val url =
                container.jdbcUrl + "?allowPublicKeyRetrieval=true&useSSL=false" +
                    credentials('&', "root", container.password).replace('?', '&')
            val schema =
                DbConnections.open(DbKind.MYSQL, url, folder, mysqlDriver()) { MySqlSchemaReader(it, "shop").read() }!!

            assertShop(schema)
        }
    }

    @Test
    fun `PostgreSQL reads no codes of who did something, and no large table through`() {
        assumeTrue(TestDatabase.runs("postgres"))
        PostgreSQLContainer(TestDatabase.image).use { container ->
            container.start()
            execute(container.jdbcUrl, container.username, container.password, ACTORS)
            val url = container.jdbcUrl + credentials('&', container.username, container.password)

            fun read(limit: Long) =
                DbConnections.open(DbKind.POSTGRESQL, url, folder, null) { PostgreSqlSchemaReader(it, "public", limit).read() }!!

            val whole = read(SchemaReader.EXACT_COUNT_BELOW)
            assertActors(whole)
            assertEquals(emptyList(), whole.unchecked)
            assertEquals(2L, whole.rowsWithoutPart["tickets"])

            val limited = read(2)
            assertEquals(emptyMap(), limited.rowsWithoutPart)
            assertEquals(emptyMap(), limited.sharedKeys.single().seenWith)
            assertEquals(2, limited.unchecked.size, limited.unchecked.toString())
        }
    }

    @Test
    fun `MySQL reads no codes of who did something, and no large table through`() {
        assumeTrue(TestDatabase.runs("mysql"))
        MySQLContainer(TestDatabase.image).withDatabaseName("shop").use { container ->
            container.start()
            execute(
                container.jdbcUrl + "?allowMultiQueries=true",
                "root",
                container.password,
                ACTORS + "UPDATE tickets SET flag = 2 WHERE id = 1; ANALYZE TABLE tickets, notes;",
            )
            val url =
                container.jdbcUrl + "?allowPublicKeyRetrieval=true&useSSL=false" +
                    credentials('&', "root", container.password).replace('?', '&')
            var loaded: String? = null

            fun read(limit: Long) =
                DbConnections.open(DbKind.MYSQL, url, folder, mysqlDriver(), { loaded = it }) {
                    MySqlSchemaReader(it, "shop", limit).read()
                }!!

            val whole = read(SchemaReader.EXACT_COUNT_BELOW)
            assertActors(whole)
            assertEquals(emptyList(), whole.unchecked)
            assertTrue(
                whole.tables
                    .single { it.name == "tickets" }
                    .column("flag")!!
                    .otherThanYesNo,
            )
            assertEquals(mysqlDriver().fileName.toString(), loaded)

            val limited = read(2)
            assertFalse(
                limited.tables
                    .single { it.name == "tickets" }
                    .column("flag")!!
                    .otherThanYesNo,
            )
            assertTrue(limited.unchecked.any { it.text.startsWith("tickets:") && "in flag" in it.text }, limited.unchecked.toString())
            assertEquals(emptyMap(), limited.rowsWithoutPart)
            assertEquals(emptyMap(), limited.sharedKeys.single().seenWith)
        }
    }

    private fun assertActors(schema: DbSchema) {
        val tickets = schema.tables.single { it.name == "tickets" }
        assertEquals(listOf("new", "old"), tickets.column("status")!!.codes)
        ACTOR_COLUMNS.forEach { assertNull(tickets.column(it)!!.codes, it) }
    }

    private fun credentials(
        next: Char,
        user: String,
        password: String,
    ) = "${next}user=$user&password=$password"

    private fun execute(
        url: String,
        user: String,
        password: String,
        sql: String,
    ) = DriverManager.getConnection(url, user, password).use { connection: Connection ->
        connection.createStatement().use { it.execute(sql) }
    }

    private fun assertShop(schema: DbSchema) {
        val tables = schema.tables.associateBy { it.name }
        assertEquals(listOf("order_id", "line_no"), tables.getValue("order_lines").primaryKey)
        assertEquals(
            "categories",
            tables
                .getValue("products")
                .foreignKeys
                .single()
                .table,
        )
        assertEquals(3L, tables.getValue("products").rows)
        assertEquals(
            listOf("new", "paid", "shipped"),
            tables
                .getValue("orders")
                .columns
                .single { it.name == "status" }
                .codes,
        )
    }
}

private val ACTOR_COLUMNS = listOf("owner", "created_by", "assigned_to", "sales_rep", "agent")

// Four tickets whose persons are initials that look like codes, and a table that shares their key.
private val ACTORS =
    "CREATE TABLE tickets (id int PRIMARY KEY, status varchar(3) NOT NULL, flag boolean NOT NULL, " +
        ACTOR_COLUMNS.joinToString { "$it varchar(3) NOT NULL" } + ");" +
        "CREATE TABLE notes (id int PRIMARY KEY, FOREIGN KEY (id) REFERENCES tickets (id));" +
        listOf("1, 'new'", "2, 'new'", "3, 'old'", "4, 'old'").joinToString("") {
            "INSERT INTO tickets (id, status, flag, ${ACTOR_COLUMNS.joinToString()}) VALUES ($it, FALSE, " +
                "${ACTOR_COLUMNS.joinToString { "'jd'" }});"
        } +
        "INSERT INTO notes VALUES (1), (2);"

internal fun mysqlDriver(): Path =
    Path.of(
        Class
            .forName("com.mysql.cj.jdbc.Driver")
            .protectionDomain.codeSource.location
            .toURI(),
    )
