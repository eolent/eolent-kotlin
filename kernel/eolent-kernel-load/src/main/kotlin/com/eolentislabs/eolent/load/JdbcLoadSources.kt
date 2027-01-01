package com.eolentislabs.eolent.load

import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * An old database, read in one read-only, repeatable-read transaction: every entry of a run sees the same moment, and no
 * statement can write. The URL is never part of an exception or a log, and neither is a message of the database, which
 * can repeat values. The JDBC driver is the application's.
 */
public sealed class JdbcLoadSource(
    private val url: String,
) : LoadSource {
    override fun open(): LoadSnapshot {
        var connection: Connection? = null
        try {
            connection = DriverManager.getConnection(url)
            val readAt = begin(connection)
            return Snapshot(connection, readAt)
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: Exception,
        ) {
            connection?.close()
            throw failed(failure)
        }
    }

    /** Begins the read-only transaction and takes its snapshot; answers the time of the database. */
    internal abstract fun begin(connection: Connection): Instant

    internal abstract fun quote(name: String): String

    internal abstract fun stream(connection: Connection): java.sql.PreparedStatement.() -> Unit

    internal abstract fun canWrite(
        connection: Connection,
        table: String,
    ): Boolean

    internal abstract fun value(
        rows: ResultSet,
        index: Int,
        type: String,
    ): Any?

    // schema.table, or a table of the search path.
    internal fun table(name: String): String = name.split('.').joinToString(".", transform = ::quote)

    // No cause: its message can hold the server, the user or a value. Where it was thrown goes on without it.
    private fun failed(failure: Exception): LoadFailedException {
        val what = (failure as? SQLException)?.sqlState?.takeIf { it.isNotEmpty() } ?: failure.javaClass.simpleName
        return LoadFailedException("The old database could not be read ($what).")
            .also { it.trace = LoadStopped.trace(failure) }
    }

    private fun <T> reading(work: () -> T): T =
        try {
            work()
        } catch (failure: SQLException) {
            // A query that writes ends here: the transaction is read only (25006).
            throw failed(failure)
        }

    private inner class Snapshot(
        private val connection: Connection,
        override val readAt: Instant,
    ) : LoadSnapshot {
        override fun canWrite(tables: List<String>): Boolean = reading { tables.any { canWrite(connection, it) } }

        override fun read(
            read: LoadRead,
            row: (List<Any?>) -> Unit,
        ) {
            val from = if (read.query == null) table(read.from) else "(\n${read.query}\n)"
            if (read.query != null) checkQuery(from, read.isSecret)
            val statement =
                reading { connection.prepareStatement(sql(read, from), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY) }
            statement.use {
                val rows =
                    reading {
                        stream(connection).invoke(statement)
                        statement.executeQuery()
                    }
                val types = reading { (1..rows.metaData.columnCount).map { rows.metaData.getColumnTypeName(it) } }
                while (true) {
                    val values =
                        reading {
                            if (rows.next()) types.mapIndexed { i, type -> truthful { value(rows, i + 1, type) } } else null
                        } ?: break
                    // Outside [reading]: what the caller does with a row is not a failure of the old database.
                    row(values)
                }
            }
        }

        // A number beyond reading, a date that is none, a text that is no text: the value is bad, the run goes on.
        @Suppress("TooGenericExceptionCaught")
        private fun truthful(get: () -> Any?): Any? =
            try {
                get()
            } catch (
                @Suppress("SwallowedException") unreadable: SQLException,
            ) {
                LoadBadValue
            } catch (
                @Suppress("SwallowedException") unreadable: RuntimeException,
            ) {
                LoadBadValue
            }

        private fun checkQuery(
            from: String,
            isSecret: (String) -> Boolean,
        ): Unit =
            reading {
                connection.prepareStatement("SELECT * FROM $from AS f LIMIT 0").use { statement ->
                    val columns = statement.executeQuery().metaData
                    (1..columns.columnCount).map(columns::getColumnLabel).firstOrNull(isSecret)?.let {
                        throw LoadRefusedException("The query of an entry has the secret column \"$it\" in its result.")
                    }
                }
            }

        private fun sql(
            read: LoadRead,
            from: String,
        ): String {
            fun column(
                join: Int?,
                name: String,
            ) = (if (join == null) "f" else "j$join") + "." + quote(name)
            val selected = read.columns.joinToString { column(it.join, it.name) }
            val joins =
                read.joins.withIndex().joinToString("") { (i, join) ->
                    " LEFT JOIN ${table(join.table)} AS j$i ON ${column(i, join.column)} = ${column(null, join.of)}"
                }
            val order = read.columns.take(read.keyLength).joinToString { column(it.join, it.name) }
            val sorted = if (order.isEmpty()) "" else " ORDER BY $order"
            return "SELECT $selected FROM $from AS f$joins$sorted"
        }

        // Nothing was written; the transaction ends with the connection.
        override fun close() {
            try {
                connection.rollback()
                connection.close()
            } catch (
                @Suppress("SwallowedException") gone: SQLException,
            ) {
                // The connection is gone, and the transaction with it.
            }
        }
    }

    public companion object {
        /** The environment variable that holds the JDBC URL of the old database, the user and password included. */
        public const val ENVIRONMENT_VARIABLE: String = "EOLENT_LOAD_SOURCE"

        /** The source that [ENVIRONMENT_VARIABLE] names: `jdbc:postgresql:...` or `jdbc:mysql:...`. */
        public fun fromEnvironment(): JdbcLoadSource = of(System.getenv(ENVIRONMENT_VARIABLE))

        /** The source of a JDBC URL. A refusal never repeats it. */
        public fun of(url: String?): JdbcLoadSource =
            when {
                url.isNullOrBlank() -> throw LoadRefusedException("$ENVIRONMENT_VARIABLE holds no connection string.")
                url.startsWith("jdbc:postgresql:") -> PostgreSqlLoadSource(url)
                url.startsWith("jdbc:mysql:") -> MySqlLoadSource(url)
                else -> throw LoadRefusedException("$ENVIRONMENT_VARIABLE is a jdbc:postgresql: or a jdbc:mysql: URL.")
            }

        private const val LAST_YEAR = 9999

        internal fun year(year: Int): Boolean = year in 1..LAST_YEAR
    }
}

private const val FETCH = 500

/** An old PostgreSQL database. */
public class PostgreSqlLoadSource(
    url: String,
) : JdbcLoadSource(url) {
    override fun begin(connection: Connection): Instant {
        connection.autoCommit = false
        connection.createStatement().use { statement ->
            statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            // The first query takes the snapshot, and its time is the time of the database.
            statement.executeQuery("SELECT now()").use {
                it.next()
                return it.getObject(1, OffsetDateTime::class.java).toInstant()
            }
        }
    }

    override fun quote(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

    override fun stream(connection: Connection): java.sql.PreparedStatement.() -> Unit = { fetchSize = FETCH }

    override fun canWrite(
        connection: Connection,
        table: String,
    ): Boolean =
        connection.prepareStatement("SELECT has_table_privilege(to_regclass(?), 'INSERT, UPDATE, DELETE')").use { statement ->
            statement.setString(1, table(table))
            statement.executeQuery().use { it.next() && it.getBoolean(1) }
        }

    override fun value(
        rows: ResultSet,
        index: Int,
        type: String,
    ): Any? {
        if (rows.getObject(index) == null) return null
        return when (type) {
            "timestamptz" -> rows.getObject(index, OffsetDateTime::class.java).takeIf { year(it.year) } ?: LoadBadValue
            "timestamp" -> rows.getObject(index, LocalDateTime::class.java).takeIf { year(it.year) } ?: LoadBadValue
            "date" -> rows.getObject(index, LocalDate::class.java).takeIf { year(it.year) } ?: LoadBadValue
            "numeric", "money" -> rows.getBigDecimal(index)
            "bool" -> rows.getBoolean(index)
            "uuid" -> rows.getObject(index, UUID::class.java)
            "bytea" -> rows.getBytes(index)
            else -> other(rows.getObject(index))
        }
    }

    // Enumerations, json and the like arrive as the driver's plain object with their text; intervals, times, arrays
    // and geometric values have no form a field takes.
    private fun other(value: Any): Any =
        when {
            value is String || value is Int || value is Long || value is Short || value is Float || value is Double -> value
            value.javaClass.name == "org.postgresql.util.PGobject" -> value.toString()
            else -> LoadBadValue
        }
}

/** An old MySQL database. */
public class MySqlLoadSource(
    url: String,
) : JdbcLoadSource(url) {
    override fun begin(connection: Connection): Instant {
        connection.autoCommit = false
        connection.createStatement().use { statement ->
            // A TIMESTAMP is then read in UTC, whatever zone the server is in.
            statement.execute("SET SESSION time_zone = '+00:00'")
            statement.execute("SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ")
            statement.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
            statement.executeQuery("SELECT UTC_TIMESTAMP(6)").use {
                it.next()
                return it.getObject(1, LocalDateTime::class.java).toInstant(ZoneOffset.UTC)
            }
        }
    }

    override fun quote(name: String): String = "`" + name.replace("`", "``") + "`"

    // The driver's row-by-row reading.
    override fun stream(connection: Connection): java.sql.PreparedStatement.() -> Unit = { fetchSize = Int.MIN_VALUE }

    // What the grants of the user itself say; a privilege through a role is not seen.
    override fun canWrite(
        connection: Connection,
        table: String,
    ): Boolean {
        val dot = table.lastIndexOf('.')
        val sql =
            "SELECT COUNT(*) FROM (" +
                "SELECT grantee FROM information_schema.user_privileges WHERE privilege_type IN ('INSERT','UPDATE','DELETE') " +
                "AND grantee = $GRANTEE " +
                "UNION ALL SELECT grantee FROM information_schema.schema_privileges WHERE privilege_type IN ('INSERT','UPDATE','DELETE') " +
                "AND grantee = $GRANTEE AND COALESCE(?, DATABASE()) LIKE table_schema " +
                "UNION ALL SELECT grantee FROM information_schema.table_privileges WHERE privilege_type IN ('INSERT','UPDATE','DELETE') " +
                "AND grantee = $GRANTEE AND table_schema = COALESCE(?, DATABASE()) AND table_name = ?) AS granted"
        return connection.prepareStatement(sql).use { statement ->
            val schema = if (dot < 0) null else table.substring(0, dot)
            statement.setString(1, schema)
            statement.setString(2, schema)
            statement.setString(TABLE_PARAMETER, table.substring(dot + 1))
            statement.executeQuery().use { it.next() && it.getInt(1) > 0 }
        }
    }

    override fun value(
        rows: ResultSet,
        index: Int,
        type: String,
    ): Any? {
        if (type == "DATETIME" || type == "TIMESTAMP") {
            val moment = rows.getObject(index, LocalDateTime::class.java) ?: return null
            if (!year(moment.year)) return LoadBadValue
            return if (type == "TIMESTAMP") moment.atOffset(ZoneOffset.UTC) else moment
        }
        if (type == "DATE") return rows.getObject(index, LocalDate::class.java)?.let { if (year(it.year)) it else LoadBadValue }
        if (type == "YEAR") return rows.getInt(index).takeUnless { rows.wasNull() }
        val value = rows.getObject(index) ?: return null
        return when (value) {
            is java.sql.Time, is java.util.Date -> LoadBadValue
            else -> value
        }
    }

    private companion object {
        const val TABLE_PARAMETER = 3
        const val GRANTEE = "CONCAT('''', REPLACE(CURRENT_USER(), '@', '''@'''), '''')"
    }
}
