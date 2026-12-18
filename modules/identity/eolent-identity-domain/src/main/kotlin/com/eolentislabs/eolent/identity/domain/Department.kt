package com.eolentislabs.eolent.identity.domain

import java.time.Instant
import java.util.UUID

/**
 * A department of a tenant: a group of people whose records they share (hub ADR 0034, `spec/record-access.md`). The
 * tenant keeps its departments here. A department is deactivated, never deleted, so the records that name it stay
 * explainable: an inactive department cannot be named by a new record, and its members do not see records through it.
 */
public class Department(
    public val id: UUID,
    public val tenantId: UUID,
    public var name: String,
    public var isActive: Boolean,
    public val createdAt: Instant,
    public var updatedAt: Instant,
    /** The version the API shows as the ETag. */
    public var version: String,
) {
    /** The name as it is compared: trimmed and lower case, so two departments cannot differ only by case. */
    public val normalizedName: String get() = normalize(name)

    public companion object {
        public const val NAME_LENGTH: Int = 100

        public fun normalize(name: String): String = name.trim().lowercase()
    }
}
