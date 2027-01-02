package com.eolentislabs.eolent.kernel.audit

import com.eolentislabs.eolent.kernel.errors.Confirmations
import com.eolentislabs.eolent.kernel.events.ActorType
import com.eolentislabs.eolent.kernel.events.EventContext
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.events.SystemComponent
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Creates audit events (hub `spec/audit.md` section 1.1): an entry wrapped in `audit.entry.recorded`, or in
 * `audit.host-entry.recorded` when it has no tenant. The entry `id` is the event id, so the audit module's write is
 * idempotent, and the entry's `traceId` is the trace id of the event's `traceparent`. The audit module's manifest, which
 * declares both events, must be installed.
 */
@Suppress("TooManyFunctions") // One function per kind of audit entry.
public class AuditEntryFactory(
    private val events: EventEnvelopeFactory,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val options: AuditOptions = AuditOptions(),
) {
    /**
     * The audit event of a change of [resourceType] (`Identity.User`). [tenantId] is the tenant of the changed entity, or
     * null for an entity that belongs to no tenant; it decides the event type and must be the current tenant, so an entry
     * is never filed under a tenant other than its own. [action] is the action name for [AuditKind.ACTION].
     * [actorExtensions] are added to `actor`; each name starts with `x-`.
     *
     * @throws IllegalArgumentException the kind is not one of a change, or the tenant is not the current one.
     */
    public fun createChange(
        kind: AuditKind,
        resourceType: String,
        resourceId: String?,
        tenantId: UUID?,
        changes: List<AuditChange> = emptyList(),
        action: String? = null,
        actorExtensions: Map<String, String> = emptyMap(),
    ): EventEnvelope {
        require(actorExtensions.keys.all { it.startsWith("x-") && it.length > 2 }) {
            "An actor carries only x- properties beyond those of the audit log contract: ${actorExtensions.keys}."
        }
        require(kind in CHANGE_KINDS) { "A change is recorded as ${CHANGE_KINDS.joinToString { it.wireName }}, not ${kind.wireName}." }
        // The warnings that the change of this record passed (hub spec/warnings.md section 4).
        val confirmed = resourceId?.let(Confirmations::take).orEmpty()
        return build(kind, resourceType, resourceId, tenantId, changes, action, actorExtensions, confirmed = confirmed)
    }

    /**
     * The audit event of a change of one line of a record (hub `spec/lines.md` section 8): a change as [createChange]
     * writes it, that names in `parent` the record the line belongs to.
     *
     * @throws IllegalArgumentException the kind is not create, update or delete, or the tenant is not the current one.
     */
    @Suppress("LongParameterList")
    public fun createLineChange(
        kind: AuditKind,
        resourceType: String,
        resourceId: String?,
        tenantId: UUID?,
        changes: List<AuditChange>,
        parentType: String,
        parentId: String,
    ): EventEnvelope {
        require(kind in LINE_KINDS) { "A line is recorded as ${LINE_KINDS.joinToString { it.wireName }}, not ${kind.wireName}." }
        requireResourceType(parentType)
        return build(kind, resourceType, resourceId, tenantId, changes, null, emptyMap(), parent = parentType to parentId)
    }

    /**
     * The audit event of an import (hub `spec/import.md` section 6): `kind` `action`, `action` `import`, the entity with
     * no id, and [count] records created.
     */
    public fun createImport(
        resourceType: String,
        tenantId: UUID?,
        count: Int,
    ): EventEnvelope = build(AuditKind.ACTION, resourceType, null, tenantId, emptyList(), "import", emptyMap(), count)

    /**
     * The one entry of an operation over several records (hub `spec/many-rows.md` section 5): `kind` `action`, [action], no
     * resource id, and [count] records.
     */
    public fun createMany(
        resourceType: String,
        tenantId: UUID?,
        action: String,
        count: Int,
    ): EventEnvelope = build(AuditKind.ACTION, resourceType, null, tenantId, emptyList(), action, emptyMap(), count)

    /**
     * The audit event of a load of old data (hub `spec/load.md` section 7.1): `kind` `action`, `action` `load`, the
     * entity with no id, and [count] records written.
     */
    public fun createLoad(
        resourceType: String,
        tenantId: UUID?,
        count: Int,
    ): EventEnvelope = build(AuditKind.ACTION, resourceType, null, tenantId, emptyList(), "load", emptyMap(), count)

    /**
     * The entry of a change carried from an old application (hub `spec/load.md` section 7.2): its id and time are the old
     * change's, and its actor is the system with `x-component` `load`, the source and, when known, the old user's id. It
     * never names a person.
     *
     * @throws IllegalArgumentException the kind is not create, update or delete, or the tenant is not the current one.
     */
    public fun createCarried(
        resourceType: String,
        resourceId: String,
        tenantId: UUID?,
        carried: CarriedAuditEntry,
    ): EventEnvelope {
        require(carried.kind in LINE_KINDS) { "A carried change is a create, an update or a delete, not ${carried.kind.wireName}." }
        requireResourceType(resourceType)
        val context = events.currentContext()
        require(tenantId == null || tenantId == context.tenantId) { "An entry is never filed under a tenant other than its own." }
        val actor = JsonNodeFactory.instance.objectNode()
        actor.put("type", ActorType.SYSTEM.wireName).put("x-component", "load").put("x-source", carried.source)
        carried.sourceUserId?.let { actor.put("x-sourceUserId", it) }
        val entry = entry(carried.kind, "succeeded", tenantId, actor, null, null)
        entry.put("occurredAt", carried.occurredAt.truncatedTo(ChronoUnit.MILLIS).toString())
        entry.set("resource", resource(resourceType, resourceId))
        addChanges(entry, carried.changes)
        return publish(entry, tenantId, context, carried.id)
    }

    /**
     * The audit event of an opening of a resource (hub `spec/audit.md` section 1, kind `read`): a file's content, for
     * example. The caller writes it with an [OutboxWriter], in a transaction of its own, before the content leaves, so an
     * opening that happened is in the log whether or not any unit of work commits.
     */
    public fun createRead(
        resourceType: String,
        resourceId: String?,
        tenantId: UUID?,
    ): EventEnvelope = build(AuditKind.READ, resourceType, resourceId, tenantId, emptyList(), null, emptyMap())

    @Suppress("LongParameterList")
    private fun build(
        kind: AuditKind,
        resourceType: String,
        resourceId: String?,
        tenantId: UUID?,
        changes: List<AuditChange>,
        action: String?,
        actorExtensions: Map<String, String>,
        count: Int? = null,
        parent: Pair<String, String>? = null,
        confirmed: Set<String> = emptySet(),
    ): EventEnvelope {
        // Only an action entry names its action, but for the purge of a deleted record (hub spec/soft-delete.md): a delete named `purge`.
        require((kind == AuditKind.ACTION) == (action != null) || (kind == AuditKind.DELETE && action == "purge")) {
            "An action entry, and only one, names its action."
        }
        requireResourceType(resourceType)
        val context = events.currentContext()
        require(tenantId == null || tenantId == context.tenantId) {
            "The audit entry is for tenant $tenantId but the current tenant is ${context.tenantId ?: "none"}; " +
                "an entry is never filed under a tenant other than its own."
        }
        val caller = TenantContext.currentCaller
        val actor = actor(context, host = caller?.isHost == true)
        // A system actor names the component acting in this scope (a job run); what the caller gives explicitly wins.
        if (context.actorType == ActorType.SYSTEM) SystemComponent.current?.extensions?.forEach { (name, value) -> actor.put(name, value) }
        actorExtensions.forEach { (name, value) -> actor.put(name, value) }
        val entry = entry(kind, "succeeded", tenantId, actor, context.onBehalfOf)
        entry.set("resource", resource(resourceType, resourceId))
        parent?.let { (type, id) -> entry.putObject("parent").put("type", type).put("id", id) }
        action?.let { entry.put("action", it) }
        count?.let { entry.put("count", it) }
        confirmed.forEach { entry.withArrayProperty("confirmed").addObject().put("code", it) }
        addChanges(entry, changes)
        return publish(entry, tenantId, context)
    }

    // The entry of a numbered record is made before its number is taken: its changes are said once the record has it.
    internal fun withChanges(
        envelope: EventEnvelope,
        changes: List<AuditChange>,
    ): EventEnvelope {
        val data = envelope.data.deepCopy()
        addChanges(data, changes)
        return envelope.copy(data = data)
    }

    private fun addChanges(
        entry: ObjectNode,
        changes: List<AuditChange>,
    ) {
        if (changes.isEmpty()) return
        val items = entry.putArray("changes")
        changes.take(options.maxChanges).forEach { items.add(it.toJson()) }
        if (changes.size > options.maxChanges) entry.put("changesTruncated", true)
    }

    /**
     * The audit event of a denied attempt (hub `spec/audit.md` section 1): [caller] lacked the permission of the operation,
     * its feature was off, or a host principal named a tenant without the switching permission. [tenantId] is taken as
     * given, not checked against the current tenant: it is the tenant the resolver resolved, null for an operation that
     * has none, or for a refused switch the named tenant when it exists. The resource names the entity but never an id: whether an
     * id is visible to the tenant is not looked up for a refused request. With [suppressed] it is the summary of a
     * rate-limit window: no resource, `suppressed` set.
     */
    public fun createDenied(
        caller: Caller,
        tenantId: UUID?,
        kind: AuditKind,
        operation: String?,
        resourceType: String?,
        suppressed: Int? = null,
    ): EventEnvelope {
        require(suppressed == null || suppressed > 0) { "A summary counts at least one attempt." }
        resourceType?.let(::requireResourceType)
        // The actor and tenant are those of the attempt, given explicitly: a summary is about an earlier request.
        val context = EventContext.of(tenantId, caller)
        val entry = entry(kind, "denied", tenantId, actor(context, host = caller.isHost), context.onBehalfOf, operation)
        if (suppressed == null && resourceType != null) entry.set("resource", resource(resourceType, null))
        suppressed?.let { entry.put("suppressed", it) }
        return publish(entry, tenantId, context)
    }

    /**
     * The audit event of an accepted tenant switch (hub `spec/audit.md` section 1): [host] acts within [tenantId] by the
     * permission to switch tenants. It records the switch, not the result of the request, and has no resource.
     */
    public fun createTenantSwitch(
        host: Caller,
        tenantId: UUID,
        operation: String?,
    ): EventEnvelope {
        require(host.kind == PrincipalKind.HOST) { "Only a host principal switches tenants." }
        val context = EventContext.of(tenantId, host)
        val entry = entry(AuditKind.TENANT_SWITCH, "succeeded", tenantId, actor(context, host = true), null, operation)
        return publish(entry, tenantId, context)
    }

    private fun entry(
        kind: AuditKind,
        outcome: String,
        tenantId: UUID?,
        actor: ObjectNode,
        onBehalfOf: UUID?,
        operation: String? = AuditOperation.current,
    ): ObjectNode {
        val entry = JsonNodeFactory.instance.objectNode()
        entry.put("occurredAt", clock.instant().truncatedTo(ChronoUnit.MILLIS).toString())
        if (tenantId == null) entry.putNull("tenantId") else entry.put("tenantId", tenantId.toString())
        entry.set("actor", actor)
        onBehalfOf?.let { entry.putObject("onBehalfOf").put("type", "user").put("id", it.toString()) }
        entry.put("kind", kind.wireName)
        entry.put("outcome", outcome)
        operation?.takeIf { it.isNotEmpty() && it.length <= AuditLimits.OPERATION }?.let { entry.put("operation", it) }
        return entry
    }

    private fun publish(
        entry: ObjectNode,
        tenantId: UUID?,
        context: EventContext,
        id: UUID = LoadScope.ordinaryIds(ids::next),
    ): EventEnvelope {
        val trace = events.currentTrace()
        entry.put("id", id.toString())
        entry.put("traceId", trace.traceId)
        return events.create(if (tenantId == null) HOST_ENTRY_EVENT else ENTRY_EVENT, entry, null, id, context, trace)
    }

    public companion object {
        /** The event of an entry that has a tenant. */
        public const val ENTRY_EVENT: String = "audit.entry.recorded"

        /** The event of an entry that has no tenant. */
        public const val HOST_ENTRY_EVENT: String = "audit.host-entry.recorded"

        private val LINE_KINDS = setOf(AuditKind.CREATE, AuditKind.UPDATE, AuditKind.DELETE)

        private val CHANGE_KINDS = setOf(AuditKind.CREATE, AuditKind.UPDATE, AuditKind.DELETE, AuditKind.RESTORE, AuditKind.ACTION)

        private fun requireResourceType(type: String) {
            require(type.isNotEmpty() && type.length <= AuditLimits.RESOURCE_TYPE) {
                "A resource type has 1 to ${AuditLimits.RESOURCE_TYPE} characters."
            }
        }

        private fun actor(
            context: EventContext,
            host: Boolean,
        ): ObjectNode {
            val actor = JsonNodeFactory.instance.objectNode().put("type", context.actorType.wireName)
            context.actorId?.let { actor.put("id", it.toString()) }
            if (host && context.actorType == ActorType.USER) actor.put("level", "host")
            return actor
        }

        // A resource id longer than the store keeps is left out rather than cut, so no entry names a wrong id.
        private fun resource(
            type: String,
            id: String?,
        ): ObjectNode {
            val resource = JsonNodeFactory.instance.objectNode().put("type", type)
            id?.takeIf { it.length <= AuditLimits.RESOURCE_ID }?.let { resource.put("id", it) }
            return resource
        }
    }
}
