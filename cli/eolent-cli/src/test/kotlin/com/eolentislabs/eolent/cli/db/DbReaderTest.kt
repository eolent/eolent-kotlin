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

internal fun mysqlDriver(): Path =
    Path.of(
        Class
            .forName("com.mysql.cj.jdbc.Driver")
            .protectionDomain.codeSource.location
            .toURI(),
    )
