package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.persistence.UniqueRule
import com.eolentislabs.eolent.kernel.persistence.UniqueRules
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import jakarta.persistence.EntityManagerFactory
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.persister.entity.AbstractEntityPersister
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * The unique rules as the database has them (the indexes are written by the migrations, so no mapping knows them), their
 * columns read back to the properties of the entities of the persistence unit. A table is read once, when a violation of
 * one of its rules first needs it, on a connection of its own: the failed transaction cannot answer.
 */
internal class CatalogUniqueRules(
    private val factory: () -> EntityManagerFactory?,
    private val dataSource: () -> DataSource?,
    private val tenancy: () -> TenancyOptions?,
) : UniqueRules {
    private val logger: System.Logger = System.getLogger(CatalogUniqueRules::class.java.name)
    private val known = ConcurrentHashMap<String, Map<String, UniqueRule>>()

    private class Table(
        val tenantData: Boolean,
        val properties: Map<String, String>,
    )

    private val tables: Map<String, Table> by lazy { mappedTables() }

    override fun read(failure: Throwable): UniqueViolationException? = UniqueViolations.read(failure)

    @Suppress("TooGenericExceptionCaught")
    override fun ruleOf(violation: UniqueViolationException): UniqueRule? {
        val constraint = violation.constraintName?.lowercase() ?: return null
        return try {
            val table = violation.tableName?.let(::simpleName)
            if (table != null) {
                rulesOf(table)[constraint]
            } else {
                // A server that names no table: the name has to be of one rule only.
                tables.keys.mapNotNull { rulesOf(it)[constraint] }.singleOrNull()
            }
        } catch (exception: Exception) {
            // The answer is then a 409 that names nothing; the reason is an operator's to see.
            logger.log(System.Logger.Level.WARNING, "The unique rules of the database could not be read", exception)
            null
        }
    }

    private fun rulesOf(table: String): Map<String, UniqueRule> {
        known[table]?.let { return it }
        val mapped = tables[table] ?: return emptyMap()
        val source = dataSource() ?: return emptyMap()
        val columns = source.connection.use { indexes(it, table) }
        val single = tenancy()?.builtInTenantId != null
        val rules =
            columns.mapValues { (_, names) ->
                val properties = names.filter { it != TENANT_COLUMN }.map { mapped.properties[it] }
                UniqueRule(
                    properties = if (properties.isEmpty() || null in properties) null else properties.filterNotNull(),
                    acrossTenants = !single && mapped.tenantData && TENANT_COLUMN !in names,
                )
            }
        known[table] = rules
        return rules
    }

    // Index name to column names, in the order of the index.
    private fun indexes(
        connection: Connection,
        table: String,
    ): Map<String, List<String>> {
        val columns = mutableMapOf<String, MutableList<String>>()
        connection.metaData.getIndexInfo(connection.catalog, connection.schema, table, true, true).use { rows ->
            while (rows.next()) {
                // A row of table statistics has neither.
                val index = rows.getString("INDEX_NAME")?.lowercase()
                val column = rows.getString("COLUMN_NAME")?.let(::simpleName)
                if (index != null && column != null) columns.getOrPut(index) { mutableListOf() }.add(column)
            }
        }
        return columns
    }

    private fun mappedTables(): Map<String, Table> {
        val sessions = factory()?.unwrap(SessionFactoryImplementor::class.java) ?: return emptyMap()
        val found = mutableMapOf<String, Table>()
        sessions.mappingMetamodel.forEachEntityDescriptor { descriptor ->
            val persister = descriptor as? AbstractEntityPersister ?: return@forEachEntityDescriptor
            val properties = mutableMapOf<String, String>()
            persister.identifierColumnNames.singleOrNull()?.let { column ->
                persister.identifierPropertyName?.let { properties[simpleName(column)] = it }
            }
            persister.propertyNames.forEachIndexed { at, property ->
                persister.getPropertyColumnNames(at).singleOrNull()?.let { column -> properties[simpleName(column)] = property }
            }
            found[simpleName(persister.tableName)] =
                Table(TenantScopedEntity::class.java.isAssignableFrom(persister.mappedClass), properties)
        }
        return found
    }

    private fun simpleName(name: String): String = name.substringAfterLast('.').trim('"', '`').lowercase()

    private companion object {
        const val TENANT_COLUMN = "tenant_id"
    }
}
