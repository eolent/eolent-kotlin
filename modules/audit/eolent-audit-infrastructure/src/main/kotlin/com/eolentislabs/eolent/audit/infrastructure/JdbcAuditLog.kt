package com.eolentislabs.eolent.audit.infrastructure

import com.eolentislabs.eolent.audit.application.AuditEntryCheck
import com.eolentislabs.eolent.audit.application.AuditFilter
import com.eolentislabs.eolent.audit.application.AuditLogReader
import com.eolentislabs.eolent.audit.application.AuditPage
import com.eolentislabs.eolent.audit.application.AuditPosition
import com.eolentislabs.eolent.audit.application.AuditStore
import com.eolentislabs.eolent.audit.domain.AuditRecord
import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.kernel.audit.HistoryEntries
import com.eolentislabs.eolent.kernel.audit.HistoryEntry
import com.eolentislabs.eolent.kernel.audit.HistoryPosition
import com.eolentislabs.eolent.kernel.audit.RecordHistoryReader
import com.networknt.schema.Schema
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.Optional
import java.util.UUID

/**
 * The audit log's tables on plain JDBC: insert only, and every read names the tenant itself (the tables are read with
 * plain SQL, so the data layer's tenant filter does not apply).
 */
public class JdbcAuditLog(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : AuditStore,
    AuditLogReader,
    RecordHistoryReader {
    override fun append(record: AuditRecord) {
        val host = record.tenantId == null
        val table = if (host) HOST_TABLE else TABLE
        val columns = (if (host) "" else "tenant_id, ") + COLUMNS
        val marks = List(columns.split(",").size) { "?" }.joinToString(", ")
        val values =
            listOfNotNull(if (host) null else vendor.uuid(record.tenantId)) +
                listOf(
                    vendor.uuid(record.id),
                    vendor.instant(record.occurredAt),
                    record.actorType,
                    vendor.uuid(record.actorId),
                    vendor.uuid(record.onBehalfOfId),
                    record.kind,
                    record.outcome,
                    record.operation,
                    record.resourceType,
                    record.resourceId,
                    record.parentType,
                    record.parentId,
                    record.traceId,
                    record.json,
                )
        // The id is claimed first, in the table of the ids of both logs, and its primary key decides: the same id
        // claimed for the same log is a redelivery, for another log a clash, refused. Deciding on the key holds when two
        // deliveries race, which a lookup before the insert would not. The consumer writes outside any transaction:
        // a delivery that stopped between the claim and the entry is completed by the redelivery, which finds its own
        // claim and writes the entry; a second write of the entry is ignored.
        claim(record)
        try {
            jdbc.sql("insert into $table ($columns) values ($marks)").params(values).update()
        } catch (failure: DataIntegrityViolationException) {
            if (UniqueViolations.read(failure) == null) throw failure
        }
    }

    private fun claim(record: AuditRecord) {
        try {
            jdbc
                .sql("insert into $IDS_TABLE (id, tenant_id) values (?, ?)")
                .params(listOf(vendor.uuid(record.id), vendor.uuid(record.tenantId)))
                .update()
        } catch (failure: DataIntegrityViolationException) {
            if (UniqueViolations.read(failure) == null) throw failure
            val owner =
                jdbc
                    .sql("select tenant_id from $IDS_TABLE where id = ?")
                    .params(listOf(vendor.uuid(record.id)))
                    .query { rs, _ -> Optional.ofNullable(vendor.uuid(rs, "tenant_id")) }
                    .single()
            require(owner.orElse(null) == record.tenantId) { "The audit entry ${record.id} is in another tenant's log." }
        }
    }

    override fun get(
        tenantId: UUID,
        id: UUID,
        hiddenResourceTypes: Set<String>,
    ): String? =
        jdbc
            .sql("select entry from $TABLE where tenant_id = ? and id = ?${hidden(hiddenResourceTypes)}")
            .params(listOf(vendor.uuid(tenantId), vendor.uuid(id)) + hiddenResourceTypes.sorted())
            .query(String::class.java)
            .optional()
            .orElse(null)

    override fun page(
        tenantId: UUID,
        filter: AuditFilter,
        limit: Int,
        after: AuditPosition?,
        ascending: Boolean,
    ): AuditPage {
        val (where, values) = conditions(tenantId, filter)
        val (keyset, keyValues) = keyset(after, ascending)
        val order = if (ascending) "occurred_at, id" else "occurred_at desc, id desc"
        val rows =
            jdbc
                .sql("select id, occurred_at, entry from $TABLE where $where$keyset order by $order limit ?")
                .params(values + keyValues + (limit + 1))
                .query {
                    rs,
                    _,
                    ->
                    Triple(checkNotNull(vendor.uuid(rs, "id")), checkNotNull(vendor.instant(rs, "occurred_at")), rs.getString("entry"))
                }.list()
        val page = rows.take(limit)
        return AuditPage(page.map { it.third }, page.map { AuditPosition(it.second, it.first) }, rows.size > limit)
    }

    override fun count(
        tenantId: UUID,
        filter: AuditFilter,
    ): Long {
        val (where, values) = conditions(tenantId, filter)
        return jdbc
            .sql("select count(*) from $TABLE where $where")
            .params(values)
            .query(Long::class.java)
            .single()
    }

    // The entries of the record and of its lines (hub spec/history.md). Each half of the condition has its own index.
    override fun read(
        tenantId: UUID,
        resourceType: String,
        resourceId: String,
        limit: Int,
        after: HistoryPosition?,
    ): HistoryEntries {
        val (keyset, keyValues) = keyset(after?.let { AuditPosition(it.occurredAt, it.id) }, ascending = false)
        val rows =
            jdbc
                .sql(
                    "select id, occurred_at, entry from $TABLE where tenant_id = ? and outcome = 'succeeded' " +
                        "and kind in ($HISTORY_KINDS) " +
                        "and ((resource_type = ? and resource_id = ?) or (parent_type = ? and parent_id = ?))$keyset " +
                        "order by occurred_at desc, id desc limit ?",
                ).params(
                    listOf(vendor.uuid(tenantId), resourceType, resourceId, resourceType, resourceId) + keyValues + (limit + 1),
                ).query { rs, _ ->
                    val position =
                        HistoryPosition(
                            checkNotNull(vendor.instant(rs, "occurred_at")),
                            checkNotNull(vendor.uuid(rs, "id")),
                        )
                    HistoryEntry(position, rs.getString("entry"))
                }.list()
        return HistoryEntries(rows.take(limit), rows.size > limit)
    }

    private fun conditions(
        tenantId: UUID,
        filter: AuditFilter,
    ): Pair<String, List<Any?>> {
        val clauses = mutableListOf("tenant_id = ?")
        val values = mutableListOf<Any?>(vendor.uuid(tenantId))
        for ((property, accepted) in filter.equal) {
            val column = requireNotNull(FILTER_COLUMNS[property]) { "$property is not filterable." }
            clauses += "$column in (${accepted.joinToString(", ") { "?" }})"
            values.addAll(accepted.map { if (property in UUID_FILTERS) vendor.uuid(UUID.fromString(it)) else it })
        }
        if (filter.hiddenResourceTypes.isNotEmpty()) {
            clauses += hidden(filter.hiddenResourceTypes).removePrefix(" and ")
            values.addAll(filter.hiddenResourceTypes.sorted())
        }
        for (range in filter.occurredAt) {
            clauses += "occurred_at ${OPERATORS.getValue(range.operator)} ?"
            values += vendor.instant(range.value)
        }
        return clauses.joinToString(" and ") to values
    }

    // An entry with no resource is never hidden: the types name what a reader may not see.
    private fun hidden(types: Set<String>): String =
        if (types.isEmpty()) "" else " and (resource_type is null or resource_type not in (${types.joinToString(", ") { "?" }}))"

    private fun keyset(
        after: AuditPosition?,
        ascending: Boolean,
    ): Pair<String, List<Any?>> {
        after ?: return "" to emptyList()
        val sign = if (ascending) ">" else "<"
        return " and (occurred_at $sign ? or (occurred_at = ? and id $sign ?))" to
            listOf(vendor.instant(after.occurredAt), vendor.instant(after.occurredAt), vendor.uuid(after.id))
    }

    private companion object {
        const val TABLE = "eolent_audit_entry"
        const val HISTORY_KINDS = "'create', 'update', 'delete', 'restore', 'action'"
        const val HOST_TABLE = "eolent_audit_host_entry"
        const val IDS_TABLE = "eolent_audit_entry_id"
        const val COLUMNS =
            "id, occurred_at, actor_type, actor_id, on_behalf_of_id, kind, outcome, operation, resource_type, resource_id, parent_type, parent_id, trace_id, entry"
        val FILTER_COLUMNS =
            mapOf(
                "actor.id" to "actor_id",
                "actor.type" to "actor_type",
                "onBehalfOf.id" to "on_behalf_of_id",
                "kind" to "kind",
                "outcome" to "outcome",
                "operation" to "operation",
                "resource.type" to "resource_type",
                "resource.id" to "resource_id",
                "traceId" to "trace_id",
            )
        val UUID_FILTERS = setOf("actor.id", "onBehalfOf.id")
        val OPERATORS = mapOf("gte" to ">=", "gt" to ">", "lte" to "<=", "lt" to "<")
    }
}

/** The check of an entry against the hub's `audit-entry.schema.json`, a copy of which this module carries. */
public class SchemaAuditEntryCheck : AuditEntryCheck {
    private val schema: Schema by lazy {
        val stream =
            SchemaAuditEntryCheck::class.java.getResourceAsStream("audit-entry.schema.json")
                ?: error("The audit entry schema is missing from the audit module.")
        stream.use { SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(it) }
    }

    override fun problems(entry: tools.jackson.databind.node.ObjectNode): List<String> =
        schema.validate(entry).map { "${it.instanceLocation.toString().ifEmpty { "(root)" }}: ${it.message}" }.distinct()
}
