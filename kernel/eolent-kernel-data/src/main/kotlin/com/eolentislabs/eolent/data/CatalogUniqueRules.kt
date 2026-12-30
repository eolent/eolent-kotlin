package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.persistence.UniqueRule
import com.eolentislabs.eolent.kernel.persistence.UniqueRules
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import jakarta.persistence.EntityManagerFactory
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.metamodel.mapping.BasicValuedModelPart
import org.hibernate.persister.collection.AbstractCollectionPersister
import org.hibernate.persister.entity.AbstractEntityPersister
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * The unique rules as the database has them (the indexes are written by the migrations, so no mapping knows them), their
 * columns read back to the properties of the entities of the persistence unit. A table is read when a violation of one of
 * its rules first needs it, and again when the violated rule is not among those read before (an index added since), on a
 * connection of its own: the failed transaction cannot answer.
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
        /** For a second table of an entity or a table of its collection: the columns that point at the row that owns it. */
        val owner: Set<String> = emptySet(),
    )

    private val tables: Map<String, Table> by lazy { mappedTables() }

    override fun read(failure: Throwable): UniqueViolationException? = UniqueViolations.read(failure)

    @Suppress("TooGenericExceptionCaught")
    override fun ruleOf(violation: UniqueViolationException): UniqueRule? {
        val constraint = violation.constraintName?.lowercase() ?: return null
        return try {
            val table = violation.tableName?.let(::simpleName)
            if (table != null) {
                rulesOf(table)[constraint] ?: rulesOf(table, again = true)[constraint]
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

    private fun rulesOf(
        table: String,
        again: Boolean = false,
    ): Map<String, UniqueRule> {
        if (!again) known[table]?.let { return it }
        val mapped = tables[table] ?: return emptyMap()
        val source = dataSource() ?: return emptyMap()
        val columns = source.connection.use { indexes(it, table) }
        val single = tenancy()?.builtInTenantId != null
        val rules =
            columns.mapValues { (_, names) ->
                val owned = mapped.owner.isNotEmpty() && names.containsAll(mapped.owner)
                val properties =
                    names.filter { it != TENANT_COLUMN && !(owned && it in mapped.owner) }.map { mapped.properties[it] }
                UniqueRule(
                    properties = if (properties.isEmpty() || null in properties) null else properties.filterNotNull(),
                    // A rule with the key of the owning row speaks of that row's values only, so of its tenant.
                    acrossTenants = !single && mapped.tenantData && TENANT_COLUMN !in names && !owned,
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

    // The tables of the entities, and those an entity owns beside its own: a second table, a table of a collection or of
    // a link. Such a table has no tenant column of its own and is tenant data when its owner is.
    private fun mappedTables(): Map<String, Table> {
        val sessions = factory()?.unwrap(SessionFactoryImplementor::class.java) ?: return emptyMap()
        val found = mutableMapOf<String, Table>()
        val more = mutableMapOf<String, Table>()
        sessions.mappingMetamodel.forEachEntityDescriptor { descriptor ->
            val persister = descriptor as? AbstractEntityPersister ?: return@forEachEntityDescriptor
            val main = simpleName(persister.tableName)
            val tenantData = TenantScopedEntity::class.java.isAssignableFrom(persister.mappedClass)
            val properties = mutableMapOf<String, MutableMap<String, String>>()
            persister.identifierColumnNames.singleOrNull()?.let { column ->
                persister.identifierPropertyName?.let { properties.getOrPut(main) { mutableMapOf() }[simpleName(column)] = it }
            }
            persister.propertyNames.forEachIndexed { at, property ->
                persister.getPropertyColumnNames(at).singleOrNull()?.let { column ->
                    // A basic property says which table of the entity holds it; any other is taken to be of the entity's own.
                    val part = persister.findAttributeMapping(property) as? BasicValuedModelPart
                    val table = simpleName(part?.containingTableExpression ?: persister.tableName)
                    properties.getOrPut(table) { mutableMapOf() }[simpleName(column)] = property
                }
            }
            found[main] = Table(tenantData, properties[main].orEmpty())
            persister.tableMappings.forEach { mapping ->
                val table = simpleName(mapping.tableName)
                if (table != main) {
                    val owner =
                        mapping.keyMapping.keyColumns
                            .map { simpleName(it.columnName) }
                            .toSet()
                    more[table] = Table(tenantData, properties[table].orEmpty(), owner)
                }
            }
        }
        sessions.mappingMetamodel.forEachCollectionDescriptor { descriptor ->
            val persister = descriptor as? AbstractCollectionPersister ?: return@forEachCollectionDescriptor
            val owner = persister.ownerEntityPersister.mappedClass
            val tenantData = TenantScopedEntity::class.java.isAssignableFrom(owner)
            val key = persister.keyColumnNames.map(::simpleName).toSet()
            more.putIfAbsent(simpleName(persister.tableName), Table(tenantData, emptyMap(), key))
        }
        // A table that is an entity's own stays that: a one-to-many is kept in the table of its elements.
        return more + found
    }

    private fun simpleName(name: String): String = name.substringAfterLast('.').trim('"', '`').lowercase()

    private companion object {
        const val TENANT_COLUMN = "tenant_id"
    }
}
