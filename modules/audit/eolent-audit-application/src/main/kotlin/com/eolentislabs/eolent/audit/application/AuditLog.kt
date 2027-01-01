package com.eolentislabs.eolent.audit.application

import com.eolentislabs.eolent.audit.domain.AuditRecord
import com.eolentislabs.eolent.kernel.audit.AuditLimits
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/** Writes entries to the log. Insert only: there is no way to change or remove an entry. */
public interface AuditStore {
    /**
     * Writes [record] once: a record whose id is already in the log is ignored (a redelivery). An id the log has for
     * another tenant is refused with [IllegalArgumentException].
     */
    public fun append(record: AuditRecord)
}

/** A bound of a time range: `gte`, `gt`, `lte` or `lt`. */
public data class AuditRange(
    val operator: String,
    val value: Instant,
)

/**
 * The filters of the list: each property and the values it may have (any of), and the ranges of `occurredAt`.
 * [hiddenResourceTypes] are resource types whose entries the reader may not see (an entity with record access whose
 * `readAll` the reader lacks, hub ADR 0034): their entries are left out, whatever else the filter asks for.
 */
public data class AuditFilter(
    val equal: Map<String, List<String>> = emptyMap(),
    val occurredAt: List<AuditRange> = emptyList(),
    val hiddenResourceTypes: Set<String> = emptySet(),
) {
    public companion object {
        /** The filterable properties (spec/audit.md section 6), as the API names them. */
        public val PROPERTIES: List<String> =
            listOf("actor.id", "actor.type", "onBehalfOf.id", "kind", "outcome", "operation", "resource.type", "resource.id", "traceId")
    }
}

/** Where a page starts: after the entry that occurred at [occurredAt] with [id], in the order of the list. */
public data class AuditPosition(
    val occurredAt: Instant,
    val id: UUID,
)

/** A page of entries (their JSON), and whether more follow. */
public data class AuditPage(
    val items: List<String>,
    val positions: List<AuditPosition>,
    val hasMore: Boolean,
)

/** Reads a tenant's log. */
public interface AuditLogReader {
    /**
     * The entry [id] of [tenantId], as JSON, or null when the tenant has none with that id, or it is about a resource of
     * one of the [hiddenResourceTypes].
     */
    public fun get(
        tenantId: UUID,
        id: UUID,
        hiddenResourceTypes: Set<String> = emptySet(),
    ): String?

    /** A page of [tenantId]'s entries, newest first unless [ascending]. */
    public fun page(
        tenantId: UUID,
        filter: AuditFilter,
        limit: Int,
        after: AuditPosition?,
        ascending: Boolean,
    ): AuditPage

    public fun count(
        tenantId: UUID,
        filter: AuditFilter,
    ): Long
}

/** Checks an entry against the hub's `audit-entry.schema.json`; the problems found, none when it is valid. */
public fun interface AuditEntryCheck {
    public fun problems(entry: ObjectNode): List<String>
}

/**
 * Writes the entries of `audit.entry.recorded` and `audit.host-entry.recorded` to the log (hub `spec/audit.md` section
 * 1.1). Each entry is checked against the schema and against its event: the entry id is the event id, and the entry's
 * tenant is the event's (none for a host entry). An entry that fails a check throws, so the dispatcher tries again and
 * then keeps the event as dead for an operator; it is never dropped. The write is idempotent on the id, so a redelivery
 * changes nothing.
 */
public class AuditConsumer(
    private val store: AuditStore,
    private val check: AuditEntryCheck,
) : EventSubscriber {
    override val eventTypes: Set<String> = setOf(ENTRY, HOST_ENTRY)

    override fun handle(envelope: EventEnvelope) {
        val entry = envelope.data
        val problems = check.problems(entry) + againstEnvelope(entry, envelope)
        require(problems.isEmpty()) { "The audit event ${envelope.id} is not a valid entry: ${problems.joinToString("; ")}" }
        store.append(record(entry))
    }

    private fun againstEnvelope(
        entry: ObjectNode,
        envelope: EventEnvelope,
    ): List<String> =
        buildList {
            if (text(entry, "id") != envelope.id.toString()) add("the entry id is not the event id")
            val tenant = text(entry, "tenantId")
            val expected = envelope.context.tenantId?.toString()
            if (tenant != expected) add("the entry's tenant is not the event's")
            if ((envelope.type == HOST_ENTRY) != (tenant == null)) add("an entry with a tenant is $ENTRY, one without is $HOST_ENTRY")
            if (text(entry, "operation").orEmpty().length > AuditLimits.OPERATION) add("operation is too long")
            if (text(entry.get("resource"), "type").orEmpty().length > AuditLimits.RESOURCE_TYPE) add("resource.type is too long")
            if (text(entry.get("resource"), "id").orEmpty().length > AuditLimits.RESOURCE_ID) add("resource.id is too long")
            if (text(entry.get("parent"), "type").orEmpty().length > AuditLimits.RESOURCE_TYPE) add("parent.type is too long")
            if (text(entry.get("parent"), "id").orEmpty().length > AuditLimits.RESOURCE_ID) add("parent.id is too long")
            if (text(entry, "traceId").orEmpty().length > AuditRecord.TRACE_ID_LENGTH) add("traceId is too long")
        }

    private fun record(entry: ObjectNode): AuditRecord {
        val actor = entry.get("actor")
        return AuditRecord(
            id = UUID.fromString(text(entry, "id")),
            tenantId = text(entry, "tenantId")?.let(UUID::fromString),
            occurredAt = Instant.parse(text(entry, "occurredAt")),
            actorType = checkNotNull(text(actor, "type")),
            actorId = text(actor, "id")?.let(UUID::fromString),
            onBehalfOfId = text(entry.get("onBehalfOf"), "id")?.let(UUID::fromString),
            kind = checkNotNull(text(entry, "kind")),
            outcome = checkNotNull(text(entry, "outcome")),
            operation = text(entry, "operation"),
            resourceType = text(entry.get("resource"), "type"),
            resourceId = text(entry.get("resource"), "id"),
            parentType = text(entry.get("parent"), "type"),
            parentId = text(entry.get("parent"), "id"),
            traceId = checkNotNull(text(entry, "traceId")),
            json = entry.toString(),
        )
    }

    private fun text(
        node: JsonNode?,
        name: String,
    ): String? = node?.get(name)?.takeIf { it.isString }?.stringValue()

    public companion object {
        public const val ENTRY: String = "audit.entry.recorded"
        public const val HOST_ENTRY: String = "audit.host-entry.recorded"
    }
}
