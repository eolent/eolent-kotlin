package com.eolentislabs.eolent.identity.domain

import java.time.Instant
import java.util.Locale
import java.util.UUID

/** Where a user stands. */
public enum class PrincipalStatus(
    /** The name the API shows and the database keeps. */
    public val apiName: String,
) {
    /** Invited; has not signed in yet, so it has no subject of the identity provider. */
    INVITED("invited"),

    /** Can sign in. */
    ACTIVE("active"),

    /** Locked out: it holds no permission, and its sign-in is refused. */
    DISABLED("disabled"),
    ;

    public companion object {
        /** The status named [name] (`invited`, `active`, `disabled`), or null. */
        public fun of(name: String?): PrincipalStatus? = entries.firstOrNull { it.apiName == name?.lowercase(Locale.ROOT) }
    }
}

/**
 * A person known to Eolent in a tenant: the id the kernel sees as `sub`, the actor of audit entries and events, and the
 * key of role assignments. The identity provider authenticates the person; this row says who they are inside Eolent.
 * Tenant-scoped and versioned.
 */
public class Principal(
    public val id: UUID,
    public val tenantId: UUID,
    /** Lower case; unique in the tenant. */
    public var email: String,
    public var displayName: String?,
    public var status: PrincipalStatus,
    /** How the row came to exist: [SOURCE_INVITED], [SOURCE_AUTO_PROVISIONED] or [SOURCE_SEED]. */
    public var source: String,
    /** The issuer and subject of the identity provider's token; null until the person first signs in. Unique in the tenant. */
    public var issuer: String?,
    public var subject: String?,
    /** When the person last signed in, written at most once per interval of the settings. */
    public var lastSeenAt: Instant?,
    public val createdAt: Instant,
    public var updatedAt: Instant,
    public var version: String,
) {
    public companion object {
        public const val SOURCE_INVITED: String = "invited"
        public const val SOURCE_SEED: String = "seed"

        /** Created at the first sign-in of a person who had no invitation, where the deployment allows it. */
        public const val SOURCE_AUTO_PROVISIONED: String = "autoProvisioned"
        public const val KIND_USER: String = "user"
        public const val EMAIL_LENGTH: Int = 254
        public const val DISPLAY_NAME_LENGTH: Int = 200
        public const val ISSUER_LENGTH: Int = 500
        public const val SUBJECT_LENGTH: Int = 200

        /** An address as it is stored and compared. */
        public fun normalizeEmail(email: String): String = email.trim().lowercase(Locale.ROOT)
    }
}
