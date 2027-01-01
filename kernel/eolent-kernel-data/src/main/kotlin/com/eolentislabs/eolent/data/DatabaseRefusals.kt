package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import jakarta.persistence.EntityManagerFactory
import org.hibernate.JDBCException
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.persister.entity.AbstractEntityPersister
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap

/**
 * Recognises the errors by which a rule of an existing database refuses a write to a table of an imported entity (hub
 * `spec/error-format.md` section 4b): PostgreSQL SQLSTATE class `23` (but not the unique `23505`) and `P0001`, MySQL
 * `3819`, `1048`, `1364`, `1451`, `1452` and `1644` or SQLSTATE `45000`. Elsewhere the same error is a fault of the
 * application. The answer says no more than that; the database's message holds the values that were sent, so neither
 * the answer nor the log takes it.
 */
internal object DatabaseRefusals {
    private const val POSTGRES_UNIQUE = "23505"
    private const val POSTGRES_RAISED = "P0001"
    private const val MYSQL_SIGNAL = "45000"
    private val MYSQL_CODES = setOf(3819, 1048, 1364, 1451, 1452, 1644)

    private val log = System.getLogger(DatabaseRefusals::class.java.name)

    // The table of an insert, update or delete as Hibernate writes it.
    private val WRITTEN = Regex("""^\s*(?:/\*.*?\*/\s*)?(?:insert\s+into|update|delete\s+from)\s+([^\s(]+)""", RegexOption.IGNORE_CASE)

    private val tables = ConcurrentHashMap<EntityManagerFactory, Set<String>>()

    /**
     * The typed error when [failure] is such a refusal; otherwise null. A statement that failed says which table it wrote;
     * a failure of the commit (a deferred constraint) has none, and then [wroteImported] says whether the unit of work
     * wrote rows of an imported entity.
     */
    fun read(
        failure: Throwable,
        factory: EntityManagerFactory,
        atCommit: Boolean,
        wroteImported: Boolean,
    ): PlatformException? {
        val causes = generateSequence(failure) { it.cause }.toList()
        val refused = causes.filterIsInstance<SQLException>().firstOrNull(::isRefusal) ?: return null
        val imported =
            if (atCommit) {
                wroteImported
            } else {
                val statement = causes.filterIsInstance<JDBCException>().firstNotNullOfOrNull { it.sql }
                val table = statement?.let { WRITTEN.find(it)?.groupValues?.get(1) }
                table != null && table.lowercase() in importedTables(factory)
            }
        if (!imported) return null
        log.log(
            System.Logger.Level.WARNING,
            "The existing database refused a write: SQLSTATE {0}, error {1}, constraint {2}, table {3}",
            refused.sqlState,
            refused.errorCode.toString(),
            serverName(refused, "getConstraint") ?: "(not given)",
            serverName(refused, "getTable") ?: "(not given)",
        )
        return PlatformException(PlatformErrors.REFUSED_BY_DATABASE)
    }

    private fun isRefusal(exception: SQLException): Boolean {
        val state = exception.sqlState.orEmpty()
        return when {
            exception.errorCode in MYSQL_CODES || state == MYSQL_SIGNAL -> true

            // MySQL reports every integrity error as 23000, a duplicate included: its codes above decide.
            exception.javaClass.name.startsWith("com.mysql") || exception.javaClass.name.startsWith("org.mariadb") -> false

            else -> state == POSTGRES_RAISED || (state.startsWith("23") && state != POSTGRES_UNIQUE)
        }
    }

    // The tables of the bound-tenant entities: the ones of another application.
    private fun importedTables(factory: EntityManagerFactory): Set<String> =
        tables.getOrPut(factory) {
            val mappings = factory.unwrap(SessionFactoryImplementor::class.java).mappingMetamodel
            factory.metamodel.entities
                .map { it.javaType }
                .filter { it.boundModule() != null }
                .mapTo(mutableSetOf()) { (mappings.getEntityDescriptor(it) as AbstractEntityPersister).tableName.lowercase() }
        }

    // PostgreSQL names the constraint and the table apart from its message; read by name, so the kernel does not depend
    // on the driver.
    private fun serverName(
        exception: SQLException,
        getter: String,
    ): String? =
        runCatching {
            val message = exception.javaClass.getMethod("getServerErrorMessage").invoke(exception) ?: return null
            message.javaClass.getMethod(getter).invoke(message) as String?
        }.getOrNull()
}

/** Whether the unit of work on this thread wrote a row of an imported entity; [BoundTenantGuard] says so. */
internal object ImportedWrites {
    private val written = ThreadLocal<Boolean>()

    fun start() = written.remove()

    fun mark() = written.set(true)

    fun happened(): Boolean = written.get() == true
}
