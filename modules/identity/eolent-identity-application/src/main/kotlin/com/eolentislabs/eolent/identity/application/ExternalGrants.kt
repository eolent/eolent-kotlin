package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One question to the company's permission service: may the person do [verb] on [resource]? */
public data class ExternalCheck(
    val resource: String,
    val verb: String,
)

/** The person the permission service knows: the issuer and subject of its tokens, and the tenant when there is one. */
public data class ExternalSubject(
    val issuer: String,
    val subject: String,
    val tenantId: UUID?,
)

/** Whether a mapping row is about tenant permissions or host permissions. */
public enum class ExternalScope { TENANT, HOST }

/** One row of the mapping: what holding [check] means in Eolent permissions, for tenant principals or host operators. */
public data class ExternalGrantRow(
    val check: ExternalCheck,
    val grants: List<String>,
    val scope: ExternalScope,
)

/** The permission service could not answer; the check that needed it fails with `503`, never passes. */
public class ExternalGrantsUnavailableException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Asks the company's permission service which of [checks] [subject] passes. */
public fun interface ExternalGrantSource {
    /** The checks of [checks] that [subject] passes; throws [ExternalGrantsUnavailableException] when it cannot tell. */
    public fun allowed(
        subject: ExternalSubject,
        checks: Collection<ExternalCheck>,
    ): Set<ExternalCheck>
}

/** The issuer and subject of a principal, read with the tenant named explicitly (no tenant scope is needed). */
public interface ExternalSubjects {
    /**
     * The subject of the user [principalId] of [tenantId]; null for a principal that is not a user (an agent), [Unknown]
     * for one never signed in.
     */
    public fun ofUser(
        tenantId: UUID,
        principalId: UUID,
    ): Found?

    /** The subject of the host operator [operatorId], or null when there is none. */
    public fun ofOperator(operatorId: UUID): Found?

    /** What is known of a principal. */
    public sealed interface Found {
        /** The principal has signed in with [subject]; [disabled] holds nothing. */
        public data class Known(
            val subject: ExternalSubject,
            val disabled: Boolean,
        ) : Found

        /** The principal exists but has no subject yet (invited, never signed in): it holds nothing from the service. */
        public data object Unknown : Found
    }
}

/**
 * The [RoleGrants] of a deployment that takes grants from an external source (hub `spec/permissions.md` section 2, hub
 * ADR 0016): the ordinary permissions of users and host operators come from the company's permission service through
 * [rows]; who is an administrator stays the identity module's ([identity]), and so do the explicit grants of agents. The
 * answer for a principal is kept for at most [cacheDuration] (60 seconds at most). When the service cannot answer and
 * nothing fresh is kept, the check fails with `503 Eolent.Unavailable`.
 */
public class ExternalRoleGrants(
    private val identity: RoleGrants,
    private val source: ExternalGrantSource,
    private val subjects: ExternalSubjects,
    private val rows: List<ExternalGrantRow>,
    private val clock: Clock,
    private val cacheDuration: Duration,
    /** Told what the permission service answered, for the report of the mapping; null records nothing. */
    private val recorder: GroupMappingRecorder? = null,
) : RoleGrants {
    init {
        require(!cacheDuration.isNegative && cacheDuration <= MAX_CACHE) { "The external grants are kept for 0 to 60 seconds." }
    }

    private data class Kept(
        val permissions: Set<PermissionName>,
        val until: Instant,
    )

    private val kept = ConcurrentHashMap<Pair<UUID?, UUID>, Kept>()

    override fun tenantGrants(
        tenantId: UUID,
        principalId: UUID,
    ): Set<PermissionName> =
        when (val found = subjects.ofUser(tenantId, principalId)) {
            // An agent has no user row: its explicit grants stay the identity module's.
            null -> identity.tenantGrants(tenantId, principalId)

            else -> granted(tenantId, principalId, found, ExternalScope.TENANT)
        }

    override fun isTenantAdministrator(
        tenantId: UUID,
        userId: UUID,
    ): Boolean = identity.isTenantAdministrator(tenantId, userId)

    // The Everyone role is not a role assignment: the host knows who is active, so it is answered here, with no call to the
    // source and no cache (hub spec/permissions.md section 2).
    override fun isActiveUser(
        tenantId: UUID,
        userId: UUID,
    ): Boolean = identity.isActiveUser(tenantId, userId)

    override fun hostGrants(principalId: UUID): Set<PermissionName> =
        subjects.ofOperator(principalId)?.let { granted(null, principalId, it, ExternalScope.HOST) }.orEmpty()

    override fun isHostAdministrator(principalId: UUID): Boolean = identity.isHostAdministrator(principalId)

    private fun granted(
        tenantId: UUID?,
        principalId: UUID,
        found: ExternalSubjects.Found,
        scope: ExternalScope,
    ): Set<PermissionName> {
        if (found !is ExternalSubjects.Found.Known || found.disabled) return emptySet()
        val key = tenantId to principalId
        val now = clock.instant()
        kept[key]?.takeIf { it.until.isAfter(now) }?.let { return it.permissions }
        val ours = rows.filter { it.scope == scope }
        val checks = ours.map { it.check }.distinct()
        if (checks.isEmpty()) return emptySet()
        val passed =
            try {
                source.allowed(found.subject, checks)
            } catch (failure: ExternalGrantsUnavailableException) {
                throw PlatformException(PlatformErrors.UNAVAILABLE, "The permission service did not answer.", failure)
            }
        // The report of the mapping learns when the service last allowed each row (never the person asked about).
        recorder?.let { r -> ours.forEach { row -> r.recordExternal(scope, row.check, row.check in passed) } }
        val permissions =
            ours
                .filter { it.check in passed }
                .flatMap { it.grants }
                .mapNotNull { runCatching { PermissionName(it) }.getOrNull() }
                .toSet()
        if (!cacheDuration.isZero) {
            if (kept.size >= MAX_ENTRIES) kept.clear()
            kept[key] = Kept(permissions, now + cacheDuration)
        }
        return permissions
    }

    private companion object {
        val MAX_CACHE: Duration = Duration.ofSeconds(60)
        const val MAX_ENTRIES = 10_000
    }
}
