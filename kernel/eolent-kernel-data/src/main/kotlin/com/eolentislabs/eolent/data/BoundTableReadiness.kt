package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.DataReadiness
import com.eolentislabs.eolent.kernel.tenancy.BoundTenantProvider
import com.eolentislabs.eolent.kernel.tenancy.BoundTenants
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import jakarta.persistence.EntityManagerFactory
import org.hibernate.Session
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.persister.entity.AbstractEntityPersister
import java.sql.Connection
import java.sql.SQLException

/**
 * The readiness of the bound tables (hub ADR 0017 and 0018, decision 12), which no migration covers: every module's bound
 * tenant exists, the tables and columns of the entities are there, no index of theirs is one the database marks as
 * invalid (PostgreSQL; MySQL builds an index whole or not at all), and no row is without an identifier. Extra columns are
 * fine. The tables are checked until they pass once: the other application's later changes are drift that shows as errors
 * of the requests, not a reason to take the host out of service.
 */
internal class BoundTableReadiness(
    private val modules: () -> ModuleSet?,
    private val provider: BoundTenantProvider,
    private val tenants: () -> TenantDirectory?,
    private val factory: () -> EntityManagerFactory?,
) : DataReadiness {
    private val log: System.Logger = System.getLogger(BoundTableReadiness::class.java.name)

    @Volatile
    private var passed = false

    // What the log said last: a probe that fails the same way again says nothing.
    @Volatile
    private var logged: String? = null

    override fun isReady(): Boolean {
        val problem = tenantProblem() ?: tableProblem()
        if (problem != null && problem != logged) log.log(System.Logger.Level.WARNING, "Not ready: $problem.")
        logged = problem
        return problem == null
    }

    // Without a tenant directory there is nothing to ask.
    private fun tenantProblem(): String? {
        val directory = tenants() ?: return null
        val missing =
            modules()?.let(BoundTenants::modules).orEmpty().firstOrNull { module ->
                provider.boundTenant(module)?.let(directory::findById) == null
            }
        return missing?.let { "the bound tenant of module $it does not exist" }
    }

    private fun tableProblem(): String? {
        val entities = factory()
        if (passed || entities == null) return null
        val classes = boundClasses(entities)
        if (classes.isEmpty()) return null
        val metamodel = entities.unwrap(SessionFactoryImplementor::class.java).mappingMetamodel
        // On a connection of the entities' own: an application may have several data sources.
        var problem: String? = null
        entities.createEntityManager().use { manager ->
            manager.unwrap(Session::class.java).doWork { connection: Connection ->
                problem =
                    classes.firstNotNullOfOrNull { type ->
                        problemOf(connection, metamodel.getEntityDescriptor(type) as AbstractEntityPersister, type)
                    }
            }
        }
        passed = problem == null
        return problem
    }

    // The names in these statements come from the mapping.
    private fun problemOf(
        connection: Connection,
        table: AbstractEntityPersister,
        type: Class<*>,
    ): String? {
        val name = table.tableName
        val columns =
            table.identifierColumnNames.toList() +
                table.propertyNames.indices.flatMap { table.getPropertyColumnNames(it).filterNotNull() }
        try {
            connection.createStatement().use { it.executeQuery("select ${columns.joinToString()} from $name where 1 = 0").close() }
        } catch (failure: SQLException) {
            return "the table $name or one of its columns is missing, or the application may not read it (${failure.message})"
        }
        return invalidIndex(connection, name) ?: withoutIdentifier(connection, table, type)
    }

    private fun invalidIndex(
        connection: Connection,
        table: String,
    ): String? {
        if (!connection.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true)) return null
        val statement =
            "select c.relname from pg_index i join pg_class c on c.oid = i.indexrelid " +
                "where not i.indisvalid and i.indrelid = to_regclass(?)"
        return connection.prepareStatement(statement).use { query ->
            query.setString(1, table)
            query.executeQuery().use { if (it.next()) "the index ${it.getString(1)} of $table is invalid" else null }
        }
    }

    // The unique index of the identifier answers this: both databases keep nulls in an index.
    private fun withoutIdentifier(
        connection: Connection,
        table: AbstractEntityPersister,
        type: Class<*>,
    ): String? =
        generateSequence<Class<*>>(type) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .filter { it.isAnnotationPresent(ImportedIdentifier::class.java) }
            .firstNotNullOfOrNull { field ->
                val column = table.toColumns(field.name).single()
                connection.createStatement().use { statement ->
                    statement.executeQuery("select 1 from ${table.tableName} where $column is null limit 1").use {
                        if (it.next()) "rows of ${table.tableName} have no value in $column" else null
                    }
                }
            }
}
