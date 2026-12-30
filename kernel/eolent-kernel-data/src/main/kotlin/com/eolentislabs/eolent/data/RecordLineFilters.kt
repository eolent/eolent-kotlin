package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.lines.LinesOf
import org.hibernate.boot.Metadata
import org.hibernate.boot.spi.BootstrapContext
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.integrator.spi.Integrator
import org.hibernate.mapping.Column
import org.hibernate.mapping.PersistentClass

/**
 * Shows a line only where its record is shown (hub `spec/lines.md` section 5), for every statement Hibernate writes on a
 * lines entity: a query, a `find`, a count, a bulk statement. No lines entity declares anything for it: each filter of
 * the record (soft delete, record access, any of the application) is given to its lines, under
 * the same name and so with the same parameters, asking through the record's row. What turns a filter of the record off
 * turns it off for the lines. The tenant of a line is filtered as every row's is. A native SQL statement passes none of
 * this, as for records.
 *
 * Hibernate runs it through `META-INF/services` while it builds the session factory, before it builds the persisters.
 */
public class RecordLineFilters : Integrator {
    override fun integrate(
        metadata: Metadata,
        bootstrapContext: BootstrapContext,
        sessionFactory: SessionFactoryImplementor,
    ) {
        val byClass = metadata.entityBindings.associateBy { it.mappedClass }
        for ((type, line) in byClass) {
            val of = type?.getAnnotation(LinesOf::class.java) ?: continue
            val record = byClass[of.record.java] ?: continue
            show(line, record, metadata, sessionFactory)
        }
    }

    private fun show(
        line: PersistentClass,
        record: PersistentClass,
        metadata: Metadata,
        sessionFactory: SessionFactoryImplementor,
    ) {
        check(record.where.isNullOrBlank()) {
            "${record.entityName} has lines and an @SQLRestriction, which its lines cannot follow: make it a @Filter."
        }
        val context = sessionFactory.sqlStringGenerationContext
        val dialect = sessionFactory.jdbcServices.dialect
        val lineTable = line.table.getQualifiedName(context)
        val column = line.getProperty(RECORD_ID).selectables.single() as Column
        val key = record.identifier.selectables.single() as Column
        val through =
            "exists (select 1 from ${record.table.getQualifiedName(context)} $RECORD " +
                "where $RECORD.${key.getQuotedName(dialect)} = {$LINE}.${column.getQuotedName(dialect)}"
        for (filter in record.filters) {
            val condition =
                filter.condition?.takeIf(String::isNotBlank)
                    ?: metadata.getFilterDefinition(filter.name).defaultFilterCondition
            // Columns stay unqualified: inside the query on the record they are the record's.
            val inside = condition.replace(PLACEHOLDER, RECORD)
            line.addFilter(filter.name, "$through and ($inside))", false, mapOf(LINE to lineTable), emptyMap())
        }
    }

    private companion object {
        const val RECORD_ID = "recordId"
        const val RECORD = "eolent_record"
        const val LINE = "eolent_line"
        val PLACEHOLDER = Regex("\\{[A-Za-z_][A-Za-z0-9_]*}")
    }
}
