package com.eolentislabs.eolent.kernel.audit

import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.manifest.ManifestTenancy
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.util.UUID

/**
 * Records the changes of audited entities in the outbox of the current unit of work (hub `spec/audit.md` section 1), so
 * an entry is committed with its change or not at all. The data layer records creates, updates, deletes and restores;
 * module code records custom actions with [recordAction]. Nothing is recorded for an entity whose manifest turns
 * `auditing` off, and nothing at all when the audit module, which declares the audit events, is not installed.
 */
public class AuditTrail(
    private val modules: ModuleSet,
    private val factory: AuditEntryFactory,
) {
    /**
     * Adds the entry of a change of [entity] in [module] to [outbox]. The tenant of the entry is the current tenant for a
     * tenant-scoped entity and none otherwise. [actorExtensions] are `x-` properties of the entry's `actor`, for example
     * the `x-component` of a `system` actor (hub `spec/audit.md` section 3).
     *
     * @throws IllegalArgumentException the module or entity is not declared.
     * @throws com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException the entity is tenant-scoped and there is no tenant.
     */
    public fun recordChange(
        outbox: Outbox,
        module: String,
        entity: String,
        kind: AuditKind,
        resourceId: String?,
        changes: List<AuditChange> = emptyList(),
        action: String? = null,
        actorExtensions: Map<String, String> = emptyMap(),
    ) {
        val (resourceType, tenantId) = audited(module, entity) ?: return
        outbox.add(factory.createChange(kind, resourceType, resourceId, tenantId, changes, action, actorExtensions))
    }

    /**
     * The entry of a change, as [recordChange] adds it, of a record that waits for a number from a series: [changes] is
     * asked for after the save has taken the number and before the commit, so the entry holds it. The actor, tenant, time
     * and trace of the entry are those of this call.
     */
    public fun recordChangeAfterNumbering(
        outbox: Outbox,
        module: String,
        entity: String,
        kind: AuditKind,
        resourceId: String?,
        changes: () -> List<AuditChange>,
    ) {
        val (resourceType, tenantId) = audited(module, entity) ?: return
        outbox.addAfterNumbering(factory.createChange(kind, resourceType, resourceId, tenantId)) { factory.withChanges(it, changes()) }
    }

    /**
     * Adds the entry of [action] on [entity]: a custom action by the name in its path (`deactivate`), or the
     * `operationId` of another mutating operation that changes no field of the entity itself.
     */
    public fun recordAction(
        outbox: Outbox,
        module: String,
        entity: String,
        resourceId: String?,
        action: String,
    ) {
        require(action.length in 1..MAX_ACTION && action.all { (it.isLetterOrDigit() && it.code < ASCII) || it == '-' }) {
            "\"$action\" is not an action name: ASCII letters, digits and hyphens, at most $MAX_ACTION characters."
        }
        recordChange(outbox, module, entity, AuditKind.ACTION, resourceId, action = action)
    }

    /**
     * Adds the one entry of an import of [count] records of [entity] (`kind` `action`, `action` `import`, no resource id,
     * hub `spec/import.md` section 6); nothing when the entity's manifest turns `auditing` off.
     */
    public fun recordImport(
        outbox: Outbox,
        module: String,
        entity: String,
        count: Int,
    ) {
        require(count >= 0) { "An import creates no fewer than no records." }
        val (resourceType, tenantId) = audited(module, entity) ?: return
        outbox.add(factory.createImport(resourceType, tenantId, count))
    }

    /**
     * Adds the one entry of a load of [count] records of [entity] (`kind` `action`, `action` `load`, no resource id, hub
     * `spec/load.md` section 7.1); nothing when the entity's manifest turns `auditing` off.
     */
    public fun recordLoad(
        outbox: Outbox,
        module: String,
        entity: String,
        count: Int,
    ) {
        require(count >= 0) { "A load writes no fewer than no records." }
        check(!LoadScope.isActive) {
            "The entry of a load is recorded after its scope is closed: inside it a unit of work publishes nothing, and " +
                "the entry would be lost."
        }
        val (resourceType, tenantId) = audited(module, entity) ?: return
        outbox.add(factory.createLoad(resourceType, tenantId, count))
    }

    // The resource type and tenant of an entry of [entity], or null when nothing is recorded for it.
    private fun audited(
        module: String,
        entity: String,
    ): Pair<String, UUID?>? {
        val manifest = requireNotNull(modules.find(module)) { "The module \"$module\" is not installed." }
        val declared =
            requireNotNull(manifest.entities.find { it.name == entity }) { "The module \"$module\" declares no entity \"$entity\"." }
        // Checked first: a misspelt entity is a programming error whether or not the audit module is installed.
        if (!declared.auditing || modules.find(AUDIT_MODULE) == null) return null
        val tenantId = if (declared.tenancy == ManifestTenancy.TENANT_SCOPED) TenantContext.requireTenantId() else null
        return "${manifest.pascalName}.$entity" to tenantId
    }

    private companion object {
        const val AUDIT_MODULE = "audit"
        const val MAX_ACTION = 100
        const val ASCII = 128
    }
}
