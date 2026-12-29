package com.eolentislabs.eolent.data

import java.nio.ByteBuffer
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/**
 * The databases of this implementation (hub ADR 0014: PostgreSQL and MySQL, both tier 1) and how plain JDBC binds and
 * reads the two types they store differently: a UUID is `uuid` on PostgreSQL and `binary(16)` on MySQL, and an instant is
 * `timestamptz` on PostgreSQL and a `datetime(6)` in UTC on MySQL.
 */
public enum class SqlVendor(
    /** The folder of the vendor's framework migrations, `db/eolent/<folder>`, as Flyway and Spring Boot name it. */
    public val folder: String,
) {
    POSTGRESQL("postgresql"),
    MYSQL("mysql"),
    ;

    /** [uuid] as a JDBC parameter. */
    public fun uuid(uuid: UUID?): Any? =
        when {
            uuid == null -> {
                null
            }

            this == MYSQL -> {
                ByteBuffer
                    .allocate(UUID_BYTES)
                    .putLong(uuid.mostSignificantBits)
                    .putLong(uuid.leastSignificantBits)
                    .array()
            }

            else -> {
                uuid
            }
        }

    /** The UUID in [column], or null. */
    public fun uuid(
        rs: ResultSet,
        column: String,
    ): UUID? =
        when (this) {
            MYSQL -> rs.getBytes(column)?.let { ByteBuffer.wrap(it).let { b -> UUID(b.long, b.long) } }
            POSTGRESQL -> rs.getObject(column, UUID::class.java)
        }

    /** [instant] as a JDBC parameter, in UTC. */
    public fun instant(instant: Instant?): Any? =
        when {
            instant == null -> null
            this == MYSQL -> LocalDateTime.ofInstant(instant, ZoneOffset.UTC)
            else -> OffsetDateTime.ofInstant(instant, ZoneOffset.UTC)
        }

    /** The instant in [column], or null. */
    public fun instant(
        rs: ResultSet,
        column: String,
    ): Instant? =
        when (this) {
            MYSQL -> rs.getObject(column, LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC)
            POSTGRESQL -> rs.getObject(column, OffsetDateTime::class.java)?.toInstant()
        }

    public companion object {
        private const val UUID_BYTES = 16

        /** The vendor that [folder] names (`postgresql`, `mysql`), as `eolent.data.vendor` gives it. */
        public fun named(folder: String): SqlVendor =
            entries.firstOrNull { it.folder == folder.lowercase() }
                ?: throw IllegalArgumentException("eolent.data.vendor is postgresql or mysql, not '$folder'.")

        /** The vendor of a JDBC URL (`jdbc:postgresql:...`, `jdbc:mysql:...`), or null for another one. */
        public fun ofUrl(url: String): SqlVendor? = entries.firstOrNull { url.startsWith("jdbc:${it.folder}:") }

        /** The vendor of [dataSource]; anything but PostgreSQL and MySQL is refused. */
        public fun of(dataSource: DataSource): SqlVendor {
            val product = dataSource.connection.use { it.metaData.databaseProductName }
            return when {
                product.equals("PostgreSQL", ignoreCase = true) -> POSTGRESQL
                product.equals("MySQL", ignoreCase = true) -> MYSQL
                else -> throw IllegalStateException("Eolent's data layer supports PostgreSQL and MySQL; the database is $product.")
            }
        }

        // PostgreSQL 40001 (serialization failure) and 40P01 (deadlock), MySQL 1213 (deadlock, also SQLSTATE 40001): the
        // transaction lost against a concurrent one.
        // MySQL 1205 (lock wait timeout) is the same loss seen later; the attempt is repeated as a whole either way.
        private const val SERIALIZATION_FAILURE = "40001"
        private const val POSTGRES_DEADLOCK = "40P01"
        private const val MYSQL_DEADLOCK = 1213
        private const val MYSQL_LOCK_WAIT_TIMEOUT = 1205

        /**
         * Whether [failure] of a commit says for certain that nothing was committed: a transaction that lost against a
         * concurrent one, a broken constraint (class 23) or an error raised by a trigger (class P0). Any other failure, a
         * lost connection above all, leaves it unknown.
         */
        internal fun isRefusedCommit(failure: Throwable): Boolean =
            isSerializationFailure(failure) ||
                generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().any {
                    val state = it.sqlState.orEmpty()
                    state.startsWith("23") || state.startsWith("P0")
                }

        /** Whether [failure] or one of its causes says the transaction lost against a concurrent one. */
        public fun isSerializationFailure(failure: Throwable): Boolean =
            generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().any {
                it.sqlState == SERIALIZATION_FAILURE || it.sqlState == POSTGRES_DEADLOCK || it.errorCode == MYSQL_DEADLOCK ||
                    it.errorCode == MYSQL_LOCK_WAIT_TIMEOUT
            }
    }
}
