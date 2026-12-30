package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import java.sql.SQLException

/**
 * Reads a unique violation out of a failed save, the same on PostgreSQL and MySQL: the constraint name is the one the
 * migration gave it, without the table prefix MySQL adds.
 */
public object UniqueViolations {
    private const val POSTGRES_UNIQUE = "23505"
    private const val MYSQL_DUPLICATE_KEY = 1062

    // MySQL: "Duplicate entry 'x' for key 'table.uq_name'" (8.0.19 and later prefix the table; older servers do not).
    private val MYSQL_KEY = Regex("""for key '([^']+)'$""")

    /** The typed error when [failure] or one of its causes is a unique violation; otherwise null. */
    public fun read(failure: Throwable): UniqueViolationException? {
        val sql = generateSequence(failure) { it.cause }.filterIsInstance<SQLException>()
        for (exception in sql) {
            if (exception.sqlState == POSTGRES_UNIQUE) {
                return UniqueViolationException(
                    serverMessage(exception, "getConstraint"),
                    failure,
                    serverMessage(exception, "getTable"),
                )
            }
            if (exception.errorCode == MYSQL_DUPLICATE_KEY) {
                val key = exception.message?.let { MYSQL_KEY.find(it)?.groupValues?.get(1) }
                // Two tables may each have an index of one name, so the table in front of it is kept.
                val table = key?.substringBeforeLast('.', "")?.ifEmpty { null }
                return UniqueViolationException(key?.substringAfterLast('.'), failure, table)
            }
        }
        return null
    }

    // The PostgreSQL driver carries the constraint in its server message; read by name, so the kernel does not depend on
    // the driver. The message text itself is in the server's language, so it is not parsed.
    private fun serverMessage(
        exception: SQLException,
        field: String,
    ): String? =
        runCatching {
            val message = exception.javaClass.getMethod("getServerErrorMessage").invoke(exception) ?: return null
            message.javaClass.getMethod(field).invoke(message) as String?
        }.getOrNull()
}
