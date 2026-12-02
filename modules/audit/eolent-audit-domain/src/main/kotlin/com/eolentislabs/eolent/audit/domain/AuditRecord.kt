package com.eolentislabs.eolent.audit.domain

import java.time.Instant
import java.util.UUID

/**
 * An audit entry as the log keeps it (hub `spec/audit.md` section 2): the columns the log is filtered by, and the whole
 * entry exactly as its event carried it. Written once, never changed.
 */
public data class AuditRecord(
    val id: UUID,
    /** Null for a host entry. */
    val tenantId: UUID?,
    val occurredAt: Instant,
    val actorType: String,
    val actorId: UUID?,
    val onBehalfOfId: UUID?,
    val kind: String,
    val outcome: String,
    val operation: String?,
    val resourceType: String?,
    val resourceId: String?,
    val traceId: String,
    /** The entry, as JSON. */
    val json: String,
) {
    public companion object {
        /** The longest trace id kept: 32 hexadecimal digits, with room to spare. */
        public const val TRACE_ID_LENGTH: Int = 64
    }
}
