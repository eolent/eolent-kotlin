package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Records what tokens carried and what the external source answered, for the report of the mapping (hub
 * `spec/permissions.md` section 2, Checking the mapping). Recording never delays a request: an implementation writes in
 * the background, at most once per name per five minutes, so a count is a lower bound.
 */
public interface GroupMappingRecorder {
    /** A token passed with [groups]; null is a token without the groups claim. */
    public fun recordToken(groups: Collection<String>?)

    /** The source answered the check of a mapping row of [scope]. */
    public fun recordExternal(
        scope: ExternalScope,
        check: ExternalCheck,
        allowed: Boolean,
    )
}

/** What a [SightingUpdate] is about. */
public object SightingKinds {
    /** A group name a token carried. */
    public const val GROUP: String = "group"

    /** A token without the groups claim. */
    public const val NO_CLAIM: String = "noclaim"

    /** One row of the external source's mapping. */
    public const val EXTERNAL: String = "external"

    /** The time recording began. */
    public const val SINCE: String = "since"

    /** The longest name a row keeps. */
    public const val MAX_NAME: Int = 200
}

/** One change to a sighting: [tokens] more, and the last-seen time moves to the time of the write when [seen]. */
public data class SightingUpdate(
    val kind: String,
    val name: String,
    val tokens: Long,
    val seen: Boolean,
)

/** A stored sighting. */
public data class Sighting(
    val kind: String,
    val name: String,
    val tokens: Long,
    val lastSeenAt: Instant?,
    val updatedAt: Instant,
)

/** Reads and writes the sightings. Host-level: no tenant. */
public interface GroupSightingStore {
    /** Applies [updates] at [now]; a parallel writer of the same row is handled inside. */
    public fun upsert(
        updates: List<SightingUpdate>,
        now: Instant,
    )

    /** Every sighting. */
    public fun list(): List<Sighting>

    /** The time recording began; the first call writes it. */
    public fun ensureSince(now: Instant): Instant

    /** Drops the rows nobody touched since [cutoff] (never the [SightingKinds.SINCE] row); how many went. */
    public fun prune(cutoff: Instant): Int
}

/** How a tenant role of the mapping stands across some tenants. */
public data class TenantRoleCounts(
    /** The users who hold the role from a mapping. */
    val holders: Int,
    /** How many of the tenants have a role of that name. */
    val tenantsWithRole: Int,
)

/**
 * Counts for the report across tenants. It names every tenant it reads (one statement, every join keeps to the tenant),
 * because a host operation runs in a caller's scope and cannot enter a tenant; no principal leaves it.
 */
public interface GroupMappingCounts {
    /** For the role named [roleName] ([GroupRoleSettings.ADMINISTRATOR] for the built-in administrator role) in [tenantIds]. */
    public fun tenantRole(
        tenantIds: Collection<UUID>,
        roleName: String,
    ): TenantRoleCounts

    /**
     * How many host operators hold the host role named [roleName] ([GroupRoleSettings.ADMINISTRATOR] for the built-in one)
     * from a mapping.
     */
    public fun hostHolders(roleName: String): Int
}

/** One mapping row of the report. */
public data class GroupMappingRow(
    val group: String,
    val role: String,
    val scope: ExternalScope,
    val holders: Int,
    val tenantsWithoutRole: Int?,
    val lastSeenAt: Instant?,
)

/** A group tokens carried that no row maps. */
public data class UnmappedGroup(
    val name: String,
    val tokens: Long,
    val lastSeenAt: Instant,
)

/** Tokens without the groups claim. */
public data class TokensWithoutGroups(
    val claim: String,
    val count: Long,
    val lastSeenAt: Instant?,
)

/** One row of the external source's mapping in the report. */
public data class ExternalGrantRowReport(
    val resource: String,
    val verb: String,
    val scope: ExternalScope,
    val grants: List<String>,
    val answers: Long,
    val lastAllowedAt: Instant?,
)

/** The report of the mapping: what tokens carried over the last [WINDOW_DAYS] days. It never says what exists at the company. */
public data class GroupMappingReport(
    val since: Instant,
    val rows: List<GroupMappingRow>,
    val unmappedGroups: List<UnmappedGroup>,
    val unmappedTruncated: Boolean,
    val tokensWithoutGroups: TokensWithoutGroups,
    val externalGrants: List<ExternalGrantRowReport>?,
) {
    public companion object {
        /** The window every count and time covers, in days. */
        public const val WINDOW_DAYS: Int = 90

        /** The most unmapped names the report lists. */
        public const val MAX_UNMAPPED: Int = 200

        /** The window as a duration. */
        public val WINDOW: Duration = Duration.ofDays(WINDOW_DAYS.toLong())

        /** The key of an external row in [Sighting.name]. */
        public fun externalKey(
            scope: ExternalScope,
            resource: String,
            verb: String,
        ): String = "${scope.name.lowercase()}\n$resource\n$verb".take(SightingKinds.MAX_NAME)
    }
}

/**
 * Makes the report of the mapping from the sightings, the mapping and the roles. The holders and the tenants without the
 * role are counted tenant by tenant (every read names its tenant), so a read costs one pass over the active tenants: it is
 * a host operation read by a person, not a request path.
 */
public class GroupMappingReports(
    private val sightings: GroupSightingStore,
    private val counts: GroupMappingCounts,
    private val tenantRoles: Map<String, String>,
    private val hostRoles: Map<String, String>,
    private val groupsClaim: String,
    /** The rows of the external source's mapping; null where grants do not come from outside. */
    private val externalRows: List<ExternalGrantRow>?,
    private val tenants: ActiveTenantList?,
    private val clock: Clock,
) {
    /** Makes the report. */
    public fun get(): GroupMappingReport {
        val now = clock.instant()
        val since = sightings.ensureSince(now)
        val window = now - GroupMappingReport.WINDOW
        val all = sightings.list()
        val groups =
            all
                .filter { it.kind == SightingKinds.GROUP && it.lastSeenAt?.let { seen -> seen >= window } == true }
                .associateBy { it.name }
        val counts = countTenantRoles()
        val rows = mutableListOf<GroupMappingRow>()
        tenantRoles.toSortedMap().forEach { (group, role) ->
            val (holders, without) = counts[role] ?: (0 to 0)
            rows +=
                GroupMappingRow(group, role, ExternalScope.TENANT, holders, without.takeIf { tenants != null }, groups[group]?.lastSeenAt)
        }
        hostRoles.toSortedMap().forEach { (group, role) ->
            rows += GroupMappingRow(group, role, ExternalScope.HOST, countHostHolders(role), null, groups[group]?.lastSeenAt)
        }
        val mapped = tenantRoles.keys + hostRoles.keys
        val unmapped =
            groups.values
                .filter { it.name !in mapped }
                .sortedWith(compareByDescending<Sighting> { it.lastSeenAt }.thenBy { it.name })
        val noClaim = all.firstOrNull { it.kind == SightingKinds.NO_CLAIM && it.lastSeenAt?.let { seen -> seen >= window } == true }
        return GroupMappingReport(
            since,
            rows,
            unmapped.take(GroupMappingReport.MAX_UNMAPPED).map { UnmappedGroup(it.name, it.tokens, checkNotNull(it.lastSeenAt)) },
            unmapped.size > GroupMappingReport.MAX_UNMAPPED,
            TokensWithoutGroups(groupsClaim, noClaim?.tokens ?: 0, noClaim?.lastSeenAt),
            externalRows?.let { external(it, all, window) },
        )
    }

    private fun external(
        rows: List<ExternalGrantRow>,
        all: List<Sighting>,
        window: Instant,
    ): List<ExternalGrantRowReport> {
        val answers = all.filter { it.kind == SightingKinds.EXTERNAL }.associateBy { it.name }
        return rows.map { row ->
            val seen = answers[GroupMappingReport.externalKey(row.scope, row.check.resource, row.check.verb)]
            val allowed = seen?.lastSeenAt?.takeIf { it >= window }
            ExternalGrantRowReport(row.check.resource, row.check.verb, row.scope, row.grants, seen?.tokens ?: 0, allowed)
        }
    }

    // For each distinct tenant role name of the mapping: the users who hold it from a mapping, across the active tenants,
    // and the active tenants that have no such role.
    private fun countTenantRoles(): Map<String, Pair<Int, Int>> {
        val active = tenants?.listActive().orEmpty()
        return tenantRoles.values.distinct().associateWith { name ->
            if (active.isEmpty()) {
                0 to 0
            } else {
                val found = counts.tenantRole(active, name)
                found.holders to active.size - found.tenantsWithRole
            }
        }
    }

    private fun countHostHolders(name: String): Int = counts.hostHolders(name)
}
