package com.eolentislabs.eolent.kernel.access

/** Who can hold a permission (manifest `scope`). */
public enum class PermissionScope {
    /** Held through a tenant's roles. */
    TENANT,

    /** Held only by host principals, through host-level roles. */
    HOST,
}

/** A permission as a module's manifest declares it. */
public data class PermissionDefinition(
    val name: PermissionName,
    val scope: PermissionScope = PermissionScope.TENANT,
    /** Groups permissions for the interface; grants nothing (section 1, hierarchy). */
    val parent: PermissionName? = null,
    /**
     * Held by every active user of the tenant through the built-in Everyone role, with no grant (section 2). Only a tenant
     * permission on [EveryonePermissions.LIST] may set it.
     */
    val heldByEveryone: Boolean = false,
)

/**
 * The permissions that may be declared `heldByEveryone` (hub `spec/permissions.md` section 2, "The list"; ADR 0038): the
 * one place this implementation keeps that list. Adding to it is a change to the hub's contract first, and the hub's
 * conformance suite checks that the set that carries the property equals it.
 */
public object EveryonePermissions {
    public val LIST: Set<PermissionName> = setOf(PermissionName("Identity.People.Read"))
}

/**
 * Every permission the installed modules declare. A permission that is not here does not exist: it cannot be granted,
 * and checking it is an error (section 1).
 */
public class PermissionCatalog(
    definitions: Collection<PermissionDefinition>,
) {
    private val byName: Map<PermissionName, PermissionDefinition> = definitions.associateBy { it.name }

    init {
        require(byName.size == definitions.size) {
            "A permission is declared twice: ${definitions.groupBy { it.name }.filterValues { it.size > 1 }.keys}"
        }
        for (definition in definitions) {
            val parent = definition.parent ?: continue
            require(parent in byName) { "${definition.name} names the parent $parent, which is not declared." }
            require(parent.module == definition.name.module) { "${definition.name} names a parent of another module: $parent." }
        }
        for (definition in definitions.filter { it.heldByEveryone }) {
            require(definition.scope == PermissionScope.TENANT) {
                "${definition.name} is held by everyone but has scope host; only a tenant permission can be."
            }
            require(definition.name in EveryonePermissions.LIST) {
                "${definition.name} is held by everyone but is not on the list in spec/permissions.md section 2."
            }
        }
        for (definition in definitions) {
            val seen = mutableSetOf(definition.name)
            var parent = definition.parent
            while (parent != null) {
                require(seen.add(parent)) { "The parent chain of ${definition.name} has a cycle." }
                parent = byName.getValue(parent).parent
            }
        }
    }

    public val all: Collection<PermissionDefinition> get() = byName.values

    /** Every permission with scope `tenant`: what the tenant administrator holds, computed now (section 2). */
    public val tenantPermissions: Set<PermissionName> = scoped(PermissionScope.TENANT)

    /** Every permission with scope `host`: what a host administrator holds, where an implementation has one. */
    public val hostPermissions: Set<PermissionName> = scoped(PermissionScope.HOST)

    /**
     * The tenant permissions every active user of the tenant holds through the Everyone role, computed now (section 2):
     * what the installed modules declare with `heldByEveryone`.
     */
    public val everyonePermissions: Set<PermissionName> =
        byName.values.filter { it.heldByEveryone && it.scope == PermissionScope.TENANT }.mapTo(sortedSetOf()) { it.name }

    public operator fun contains(name: PermissionName): Boolean = name in byName

    /** The definition of [name]; throws when it is not declared, because checking such a permission is an error. */
    public fun definitionOf(name: PermissionName): PermissionDefinition =
        byName[name] ?: throw IllegalArgumentException("The permission $name is not declared by any installed module.")

    /**
     * Expands a group when an interface grants it (section 1): [group] and every permission below it at any depth that
     * exists now, keeping only those of [scope], so a tenant role never receives a host permission this way.
     */
    public fun expandGroup(
        group: PermissionName,
        scope: PermissionScope,
    ): Set<PermissionName> {
        definitionOf(group)
        val children = byName.values.groupBy { it.parent }
        val result = sortedSetOf<PermissionName>()
        val pending = ArrayDeque(listOf(group))
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (byName.getValue(next).scope == scope) result += next
            children[next].orEmpty().forEach { pending += it.name }
        }
        return result
    }

    private fun scoped(scope: PermissionScope): Set<PermissionName> =
        byName.values.filter { it.scope == scope }.mapTo(sortedSetOf()) { it.name }
}
