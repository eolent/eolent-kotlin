package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.HostOperator
import com.eolentislabs.eolent.identity.domain.HostRole
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.outbox.Outbox
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/** The reads of the host side. They go to the stores directly. */
public class HostQueries(
    private val stores: HostStores,
    private val catalog: PermissionCatalog,
) {
    /** One operator; `404` when there is none with [id]. */
    public fun operator(id: UUID): HostOperator = stores.operators.get(id) ?: throw NotFoundException()

    public fun operators(
        limit: Int,
        after: HostPosition?,
        ascending: Boolean,
    ): HostOperatorPage = stores.operators.list(limit, after, ascending)

    public fun countOperators(): Int = stores.operators.count()

    /** The ids of the host roles each operator holds, sorted. */
    public fun roleIdsOf(operators: Collection<HostOperator>): Map<UUID, List<UUID>> = stores.assignments.roleIdsOf(operators.map { it.id })

    /** One host role; `404` when there is none with [id]. */
    public fun role(id: UUID): HostRole = stores.roles.get(id) ?: throw NotFoundException()

    public fun roles(
        limit: Int,
        after: HostPosition?,
        ascending: Boolean,
    ): HostRolePage = stores.roles.list(limit, after, ascending)

    public fun countRoles(): Int = stores.roles.count()

    /**
     * The permissions of each role, sorted: the host administrator role holds every host permission of the installed
     * modules, computed now, so a module installed later is included.
     */
    public fun permissionsOf(roles: Collection<HostRole>): Map<UUID, List<String>> {
        val granted = stores.grants.permissionsOf(roles.filterNot { it.isAdministrator }.map { it.id })
        val all = catalog.hostPermissions.map { it.toString() }.sorted()
        return roles.associate { it.id to if (it.isAdministrator) all else granted[it.id].orEmpty() }
    }
}

/** The errors of the host side and the audit entries of its changes. */
public class HostAudit(
    private val stores: HostStores,
    private val queries: HostQueries,
    private val audit: AuditTrail?,
) {
    /** What the API shows of [hostOperator], with its roles ([roleIds], or read from the store). */
    public fun shown(
        hostOperator: HostOperator,
        roleIds: List<UUID>? = null,
    ): ObjectNode {
        val node =
            JsonNodeFactory.instance
                .objectNode()
                .put("id", hostOperator.id.toString())
                .put("issuer", hostOperator.issuer)
                .put("subject", hostOperator.subject)
                .put("displayName", hostOperator.displayName)
                .put("status", hostOperator.status.apiName)
                .put("createdAt", hostOperator.createdAt.toString())
        val roles = roleIds ?: stores.assignments.roleIdsOf(listOf(hostOperator.id))[hostOperator.id].orEmpty()
        node.putArray("roleIds").also { array -> roles.forEach { array.add(it.toString()) } }
        return node
    }

    /** What the API shows of [role], with its permissions ([permissions], or read from the store). */
    public fun shown(
        role: HostRole,
        permissions: List<String>? = null,
    ): ObjectNode {
        val node =
            JsonNodeFactory.instance
                .objectNode()
                .put("id", role.id.toString())
                .put("name", role.name)
                .put("description", role.description)
                .put("isAdministrator", role.isAdministrator)
                .put("createdAt", role.createdAt.toString())
        val shown = permissions ?: queries.permissionsOf(listOf(role))[role.id].orEmpty()
        node.putArray("permissions").also { array -> shown.forEach(array::add) }
        return node
    }

    /** The audit entry of a change of the operator [id] or the host role [id] ([entity]); host entries have no tenant. */
    public fun record(
        outbox: Outbox,
        entity: String,
        kind: AuditKind,
        id: UUID,
        before: ObjectNode?,
        after: ObjectNode?,
        actorExtensions: Map<String, String> = emptyMap(),
    ) {
        audit?.recordChange(
            outbox,
            UserRules.MODULE,
            entity,
            kind,
            id.toString(),
            AuditChanges.between(before, after),
            actorExtensions = actorExtensions,
        )
    }

    public companion object {
        public const val OPERATOR: String = "HostOperator"
        public const val ROLE: String = "HostRole"

        /** A host operator with this issuer and subject is registered. */
        public val OPERATOR_EXISTS: ErrorType = ErrorType(ErrorCode.module("Identity", "HostOperators", "AlreadyExists"), 409)

        /** A host role with this name exists. */
        public val NAME_TAKEN: ErrorType = ErrorType(ErrorCode.module("Identity", "HostRoles", "NameTaken"), 409)

        /** The host administrator role is built in. */
        public val SYSTEM_ROLE: ErrorType = ErrorType(ErrorCode.module("Identity", "HostRoles", "SystemRole"), 409)

        /** The host role is still held. */
        public val IN_USE: ErrorType = ErrorType(ErrorCode.module("Identity", "HostRoles", "InUse"), 409)

        /** The change would leave the deployment without an active host administrator. */
        public val LAST_ADMINISTRATOR: ErrorType = ErrorType(ErrorCode.module("Identity", "HostRoles", "LastAdministrator"), 409)
    }
}
