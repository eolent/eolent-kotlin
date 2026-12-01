package com.eolentislabs.eolent.tools.dbsmoke

import org.flywaydb.core.Flyway
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals

class DatabaseSmokeTest {
    // Set by Gradle from -Peolent.db; a run from an IDE without it uses PostgreSQL 18.
    private val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"

    private fun container(): JdbcDatabaseContainer<*> =
        when {
            image.startsWith("postgres:") -> PostgreSQLContainer(image)
            image.startsWith("mysql:") -> MySQLContainer(image)
            else -> error("Unknown database image $image")
        }

    @Test
    fun `the database starts and takes a migration from its vendor location`() {
        container().use { db ->
            db.start()
            val vendor = if (image.startsWith("postgres:")) "postgresql" else "mysql"
            val result =
                Flyway
                    .configure()
                    .dataSource(db.jdbcUrl, db.username, db.password)
                    .locations("classpath:db/smoke/$vendor")
                    .load()
                    .migrate()
            assertEquals(1, result.migrationsExecuted)
            DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
                c.createStatement().executeQuery("select label from eolent_smoke").use { rs ->
                    rs.next()
                    assertEquals("ok", rs.getString(1))
                }
            }
            println("Smoke test passed on $image (${db.jdbcUrl.substringBefore('?')})")
        }
    }
}
