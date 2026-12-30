package com.eolentislabs.eolent.cli.db

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.MountableFile
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The adoption scripts on PostgreSQL (`-Peolent.db=postgres:17` or `18`), the text of which is eolent-dotnet's. */
internal class PostgreSqlDbAdoptionTest : DbAdoptionContract() {
    override val provider = "postgresql"

    private var database = ""

    @BeforeTest
    fun `needs PostgreSQL`() {
        assumeTrue(TestDatabase.image.startsWith("postgres:") && !TestDatabase.windows)
    }

    private fun url(name: String) = "jdbc:postgresql://${container.host}:${container.getMappedPort(PORT)}/$name"

    private fun open(name: String): Connection = DriverManager.getConnection(url(name), container.username, container.password)

    override fun newShop() {
        database = "adopt${number.incrementAndGet()}"
        open(container.databaseName).use { it.createStatement().use { statement -> statement.execute("CREATE DATABASE $database") } }
        connect().use { it.createStatement().use { statement -> statement.execute(resource("dotnet/sample-shop.postgresql.sql")) } }
    }

    override fun import(vararg words: String) {
        val connection = url(database) + "?user=${container.username}&password=${container.password}"
        assertEquals(0, run.run(connection, "--module", "Shop", "--schema", "shop", *words), run.output)
    }

    override fun connect(): Connection = open(database)

    override fun snapshot(): List<String> =
        values(
            "SELECT table_schema, table_name, column_name, data_type, is_nullable, column_default, " +
                "col_description((table_schema || '.' || table_name)::regclass, ordinal_position) " +
                "FROM information_schema.columns WHERE table_schema = 'shop' ORDER BY 1, 2, 3",
        ) + values("SELECT indexdef FROM pg_indexes WHERE schemaname = 'shop' ORDER BY 1") +
            values(
                "SELECT table_name, constraint_name FROM information_schema.table_constraints " +
                    "WHERE table_schema = 'shop' AND constraint_name NOT LIKE '%_not_null' ORDER BY 1, 2",
            )

    @Test
    fun `the scripts run in psql as their header says`() {
        newShop()
        import()
        val before = snapshot()

        // A second run of the whole file changes nothing and fails nowhere.
        repeat(2) { psql("Shop.adopt.postgresql.sql") }
        assertTrue(values("SELECT COUNT(*) FROM shop.products WHERE eolent_id IS NULL") == listOf("0"))
        psql("Shop.rollback.postgresql.sql")

        assertEquals(before, snapshot())
    }

    private fun psql(file: String) {
        container.copyFileToContainer(MountableFile.forHostPath(run.path(file)), "/tmp/$file")
        val result =
            container.execInContainer(
                "psql",
                "--username",
                container.username,
                "--dbname",
                database,
                "--set",
                "ON_ERROR_STOP=1",
                "--file",
                "/tmp/$file",
            )
        assertEquals(0, result.exitCode, result.stderr)
    }

    private companion object {
        const val PORT = 5432
        val number = AtomicInteger()
        val container: PostgreSQLContainer by lazy { PostgreSQLContainer(TestDatabase.image).also { it.start() } }
    }
}
