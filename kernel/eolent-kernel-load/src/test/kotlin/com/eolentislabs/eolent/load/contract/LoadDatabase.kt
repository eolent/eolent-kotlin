package com.eolentislabs.eolent.load.contract

import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger

/** One database server per test run (-Peolent.db), and a new database on it for every application. */
object LoadDatabase {
    val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"
    val isMySql: Boolean = image.startsWith("mysql:")

    private val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> =
            when {
                image.startsWith("postgres:") -> PostgreSQLContainer(image)
                isMySql -> MySQLContainer(image)
                else -> error("Unknown database image $image")
            }
        db.also { it.start() }
    }

    private val databases = AtomicInteger()

    val user: String get() = if (isMySql) "root" else container.username
    val password: String get() = container.password

    fun create(): String {
        val name = "load_${databases.incrementAndGet()}"
        DriverManager.getConnection(container.jdbcUrl, user, password).use { connection ->
            connection.createStatement().use { it.execute("create database $name") }
        }
        return container.jdbcUrl.replaceFirst("/${container.databaseName}", "/$name")
    }
}
