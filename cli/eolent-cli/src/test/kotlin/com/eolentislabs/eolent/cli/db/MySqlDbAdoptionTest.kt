package com.eolentislabs.eolent.cli.db

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.utility.MountableFile
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The adoption scripts on MySQL (`-Peolent.db=mysql:8.4` or `mysql:9.7`). */
internal class MySqlDbAdoptionTest : DbAdoptionContract() {
    override val provider = "mysql"

    // A change of a table takes long on MySQL, so the stops are on a root with a part of its own.
    override val stopped = arrayOf("--tables", "categories,products")

    private val driver by lazy { mysqlDriver() }

    @BeforeTest
    fun `needs MySQL`() {
        assumeTrue(TestDatabase.image.startsWith("mysql:") && !TestDatabase.windows)
    }

    private fun server(database: String = "") =
        "jdbc:mysql://${container.host}:${container.getMappedPort(PORT)}/$database?allowPublicKeyRetrieval=true&useSSL=false"

    private fun open(
        database: String,
        more: String = "",
    ): Connection = DriverManager.getConnection(server(database) + more, "root", container.password)

    private fun sql(
        database: String,
        text: String,
    ) = open(database, "&allowMultiQueries=true").use { it.createStatement().use { statement -> statement.execute(text) } }

    override fun newShop() {
        sql("", "DROP DATABASE IF EXISTS shop; CREATE DATABASE shop")
        sql("shop", resource("sample-shop.mysql.sql"))
    }

    override fun import(vararg words: String) {
        assertEquals(0, run.run(connectionString(), "--module", "Shop", "--driver", driver.toString(), *words), run.output)
    }

    override fun connectionString(): String = server("shop") + "&user=root&password=${container.password}"

    override val driverWords get() = listOf("--driver", driver.toString())

    override fun connect(): Connection = open("shop")

    override fun snapshot(): List<String> =
        values(
            "SELECT table_name, column_name, column_type, is_nullable, column_default, column_comment, extra " +
                "FROM information_schema.columns WHERE table_schema = 'shop' ORDER BY 1, 2",
        ) +
            values(
                "SELECT table_name, index_name, column_name, non_unique FROM information_schema.statistics " +
                    "WHERE table_schema = 'shop' ORDER BY 1, 2, 3",
            )

    @Test
    fun `the scripts run in the mysql client with the rights their header names`() {
        newShop()
        sql(
            "",
            "DROP USER IF EXISTS adopter; CREATE USER adopter IDENTIFIED BY 'adopter'; " +
                "GRANT SELECT, INSERT, UPDATE, CREATE, ALTER, INDEX ON shop.* TO adopter",
        )
        import()
        val before = snapshot()

        // A second run of the whole file changes nothing and fails nowhere.
        repeat(2) { client("Shop.adopt.mysql.sql") }
        listOf("categories", "products", "orders", "parties", "customers").forEach {
            assertEquals(listOf("0"), values("SELECT COUNT(*) FROM $it WHERE eolent_id IS NULL"), it)
        }
        // The other application's own insert, with its column list, gets an identifier.
        sql("shop", "INSERT INTO categories (name) VALUES ('Herbal')")
        assertEquals(listOf("1"), values("SELECT COUNT(eolent_id) FROM categories WHERE name = 'Herbal'"))
        sql("shop", "DELETE FROM categories WHERE name = 'Herbal'")
        client("Shop.rollback.mysql.sql")

        assertEquals(before, snapshot())
    }

    private fun client(file: String) {
        container.copyFileToContainer(MountableFile.forHostPath(run.path(file)), "/tmp/$file")
        val result = container.execInContainer("sh", "-c", "MYSQL_PWD=adopter mysql --user=adopter shop < /tmp/$file")
        assertEquals(0, result.exitCode, result.stderr)
    }

    @Test
    fun `odd names, a compressed table and the other application's time of the last change`() {
        sql("", "DROP DATABASE IF EXISTS shop; CREATE DATABASE shop")
        sql(
            "shop",
            "CREATE TABLE `Order Item's` (`Item Code` varchar(10) PRIMARY KEY, label varchar(20), " +
                "changed timestamp NULL DEFAULT NULL ON UPDATE CURRENT_TIMESTAMP); " +
                "CREATE TABLE packed (id bigint PRIMARY KEY, label varchar(20)) ROW_FORMAT=COMPRESSED; " +
                "INSERT INTO `Order Item's` (`Item Code`, label) VALUES ('a', 'x'), ('B', 'x'); " +
                "INSERT INTO packed VALUES (-5, 'x'), (9000000000, 'y')",
        )
        import()
        val before = snapshot()

        execute(statements("adopt"))

        assertEquals(listOf("0 0"), values("SELECT COUNT(changed), SUM(eolent_id IS NULL) FROM `Order Item's`"))
        assertEquals(listOf("2"), values("SELECT COUNT(DISTINCT eolent_id) FROM packed"))
        assertNotEquals(before, snapshot())
        execute(statements("rollback"))
        assertEquals(before, snapshot())
    }

    @Test
    fun `a table that cannot be changed while writes go on stops the script and stays as it was`() {
        sql("", "DROP DATABASE IF EXISTS shop; CREATE DATABASE shop")
        sql("shop", "CREATE TABLE notes (id int PRIMARY KEY, body text, FULLTEXT KEY (body))")
        import()
        val before = snapshot()

        val failure = assertFailsWith<AssertionError> { execute(statements("adopt")) }

        assertTrue("FULLTEXT" in failure.message!!, failure.message)
        assertEquals(before, snapshot())
    }

    @Test
    fun `behind an open transaction the script stops soon and runs again`() {
        newShop()
        import(*stopped)
        val before = snapshot()
        open("shop").use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM categories").close() }
            val start = System.nanoTime()

            val failure = assertFailsWith<AssertionError> { execute(statements("adopt")) }

            assertTrue("Lock wait timeout" in failure.message!!, failure.message)
            val waited = (System.nanoTime() - start) / NANOS_PER_MILLI
            assertTrue(waited < STOPS_WITHIN, "$waited ms")
            holder.rollback()
        }
        execute(statements("adopt"))
        execute(statements("rollback"))
        assertEquals(before, snapshot())
    }

    @Test
    fun `writes go on while a large table is adopted, also when the fill is stopped`() {
        sql("", "DROP DATABASE IF EXISTS shop; CREATE DATABASE shop")
        sql(
            "shop",
            "CREATE TABLE big (id bigint AUTO_INCREMENT PRIMARY KEY, amount int NOT NULL); " +
                "INSERT INTO big (amount) VALUES (1),(2),(3),(4),(5),(6),(7),(8),(9),(10); " +
                "INSERT INTO big (amount) SELECT a.amount FROM big a, big b, big c, big d, big e; ANALYZE TABLE big",
        )
        import()
        val adopt = statements("adopt")
        val fill = adopt.indexOfFirst { it.startsWith("UPDATE") }
        val done = AtomicBoolean()
        var writes = 0
        var longest = 0L
        var failure: Throwable? = null
        val writer =
            thread {
                runCatching {
                    open("shop").use { connection ->
                        val insert = connection.prepareStatement("INSERT INTO big (amount) VALUES (?)")
                        val update = connection.prepareStatement("UPDATE big SET amount = amount + 1 WHERE id = ?")
                        while (!done.get()) {
                            val start = System.nanoTime()
                            insert.setInt(1, writes)
                            insert.execute()
                            update.setLong(1, 1L + (writes * STRIDE) % ROWS)
                            update.execute()
                            longest = maxOf(longest, (System.nanoTime() - start) / NANOS_PER_MILLI)
                            writes++
                        }
                    }
                }.onFailure { failure = it }
            }
        try {
            // Stopped in the middle of the batches, and the whole script run again.
            execute(adopt.take(fill + 3))
            val left = values("SELECT COUNT(*) FROM big WHERE eolent_id IS NULL").single().toLong()
            assertTrue(left in 1 until ROWS, "$left")
            execute(adopt)
        } finally {
            done.set(true)
            writer.join()
        }

        println("mysql: $writes writes during the adoption of $ROWS rows, the longest $longest ms")
        assertEquals(null, failure)
        assertTrue(longest < LONGEST_WAIT, "a writer waited $longest ms")
        // Every row, filled or inserted, has a random value of its own.
        val random = "'^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-8[0-9a-f]{3}-[0-9a-f]{12}$'"
        assertEquals(
            values("SELECT COUNT(*), COUNT(*), COUNT(*) FROM big"),
            values("SELECT COUNT(eolent_id), COUNT(DISTINCT eolent_id), SUM(bin_to_uuid(eolent_id) REGEXP $random) FROM big"),
        )
        // The first group of a random value is not shared, as that of a time is.
        assertTrue(values("SELECT COUNT(DISTINCT LEFT(bin_to_uuid(eolent_id), 8)) FROM big").single().toLong() > ROWS * 9 / 10)
    }

    @Test
    fun `a binary log in statement format stops the script before its first change`() {
        newShop()
        import(*stopped)
        val before = snapshot()
        sql("", "SET GLOBAL binlog_format = 'STATEMENT'")
        try {
            val failure = assertFailsWith<AssertionError> { execute(statements("adopt")) }

            assertTrue("set binlog_format to ROW or MIXED" in failure.message!!, failure.message)
            assertEquals(before, snapshot())
        } finally {
            sql("", "SET GLOBAL binlog_format = 'ROW'")
        }
    }

    private companion object {
        const val PORT = 3306
        const val ROWS = 100_000L
        const val STRIDE = 7919L
        const val NANOS_PER_MILLI = 1_000_000L
        const val LONGEST_WAIT = 2000L
        const val STOPS_WITHIN = 10_000L
        val container: MySQLContainer by lazy { MySQLContainer(TestDatabase.image).also { it.start() } }
    }
}
