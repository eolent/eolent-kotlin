package com.eolentislabs.eolent.kernel.audit

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/** The `kind` of an audit entry (hub `spec/audit.md` section 2). */
public enum class AuditKind(
    public val wireName: String,
) {
    CREATE("create"),
    UPDATE("update"),

    /** A delete, a soft delete included. */
    DELETE("delete"),

    /** The restore of a soft-deleted entity. */
    RESTORE("restore"),

    /** A custom action, or another mutating operation. */
    ACTION("action"),

    /** A read of an entity that sets `auditReads`. */
    READ("read"),

    /** A host principal acting within a tenant. */
    TENANT_SWITCH("tenantSwitch"),
}

/**
 * One item of the change set of an entry (hub `spec/audit.md` section 5). A Kotlin null [old] or [new] means the value
 * is absent; a JSON null is a [tools.jackson.databind.node.NullNode], so a removed value and a null value differ.
 */
public class AuditChange private constructor(
    /** A JSON Pointer into the API representation of the resource. */
    public val path: String,
    public val old: JsonNode?,
    public val new: JsonNode?,
    /** True when the value is sensitive: only the fact that the property changed is recorded. */
    public val redacted: Boolean,
) {
    internal fun toJson(): ObjectNode {
        val item = JsonNodeFactory.instance.objectNode().put("path", path)
        if (redacted) return item.put("redacted", true)
        old?.let { item.set("old", it.deepCopy()) }
        new?.let { item.set("new", it.deepCopy()) }
        return item
    }

    override fun equals(other: Any?): Boolean =
        other is AuditChange && path == other.path && old == other.old && new == other.new && redacted == other.redacted

    override fun hashCode(): Int = path.hashCode()

    override fun toString(): String = toJson().toString()

    public companion object {
        /** A property that has a value after a create. */
        public fun created(
            path: String,
            value: JsonNode,
        ): AuditChange = AuditChange(path, null, value, false)

        /** A property whose value changed; [old] is null when it had none before. */
        public fun changed(
            path: String,
            old: JsonNode?,
            new: JsonNode,
        ): AuditChange = AuditChange(path, old, new, false)

        /** A property that had a value and has none afterwards. */
        public fun removed(
            path: String,
            old: JsonNode,
        ): AuditChange = AuditChange(path, old, null, false)

        /** A sensitive property that was set, changed or removed. */
        public fun secret(path: String): AuditChange = AuditChange(path, null, null, true)
    }
}

/**
 * The longest values of the entry fields an audit store keeps in columns it filters on. The schema sets no limit, so the
 * producer stays within them: a longer resource id or operation is left out of the entry.
 */
public object AuditLimits {
    public const val RESOURCE_TYPE: Int = 200
    public const val RESOURCE_ID: Int = 200
    public const val OPERATION: Int = 200
}

/**
 * A change of an old application, as [AuditTrail.recordCarried] adds it (hub `spec/load.md` section 7.2). [id] is derived
 * from the old change, so that it is stored once; [occurredAt] is the old time; [source] is the short name of the old
 * system and [sourceUserId] the old user's id, never a name or an address.
 */
public class CarriedAuditEntry(
    public val id: UUID,
    public val occurredAt: Instant,
    public val kind: AuditKind,
    public val source: String,
    public val sourceUserId: String?,
    public val changes: List<AuditChange>,
)

/** Settings of audit recording. */
public data class AuditOptions(
    /** The most items one change set holds; more are cut and the entry says so with `changesTruncated`. */
    val maxChanges: Int = 100,
    /** How many denied attempts of one actor are recorded per minute, across all tenants; more are counted and summarised. */
    val deniedPerMinute: Int = 30,
) {
    init {
        require(maxChanges > 0 && deniedPerMinute > 0) { "The limits are positive." }
    }
}

/**
 * The `operationId` of the current request, for the `operation` of its audit entries. The web layer binds it for the
 * request; like [com.eolentislabs.eolent.kernel.tenancy.TenantContext] it is a [ScopedValue].
 */
public object AuditOperation {
    private val OPERATION: ScopedValue<String> = ScopedValue.newInstance()

    /** The operation of this scope, or null outside a request. */
    public val current: String? get() = if (OPERATION.isBound) OPERATION.get() else null

    /** Runs [block] with [operationId] as the current operation. */
    public fun <T> run(
        operationId: String,
        block: () -> T,
    ): T = ScopedValue.where(OPERATION, operationId).call<T, RuntimeException> { block() }
}
