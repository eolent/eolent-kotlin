package com.eolentislabs.eolent.identity.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.identity.application.GroupSightingStore
import com.eolentislabs.eolent.identity.application.Sighting
import com.eolentislabs.eolent.identity.application.SightingKinds
import com.eolentislabs.eolent.identity.application.SightingUpdate
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant

/**
 * The sightings of the report of the mapping on plain JDBC. Host-level: no tenant, and nothing that identifies a
 * principal (a group name, a count and a time).
 */
public class JdbcGroupSightingStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : GroupSightingStore {
    override fun upsert(
        updates: List<SightingUpdate>,
        now: Instant,
    ) {
        updates.forEach { update ->
            if (bump(update, now) == 0) {
                try {
                    insert(update, now)
                } catch (failure: DataIntegrityViolationException) {
                    // Another instance added the row first: add to it.
                    if (UniqueViolations.read(failure) == null) throw failure
                    bump(update, now)
                }
            }
        }
    }

    private fun bump(
        update: SightingUpdate,
        now: Instant,
    ): Int =
        jdbc
            .sql(
                "update eolent_identity_group_sighting set tokens = tokens + ?, " +
                    "last_seen_at = " + (if (update.seen) "?" else "last_seen_at") + ", updated_at = ? where kind = ? and name = ?",
            ).params(
                listOf(update.tokens) + (if (update.seen) listOf(vendor.instant(now)) else emptyList()) +
                    listOf(vendor.instant(now), update.kind, update.name),
            ).update()

    private fun insert(
        update: SightingUpdate,
        now: Instant,
    ) {
        jdbc
            .sql("insert into eolent_identity_group_sighting (kind, name, tokens, last_seen_at, updated_at) values (?, ?, ?, ?, ?)")
            .params(listOf(update.kind, update.name, update.tokens, vendor.instant(now.takeIf { update.seen }), vendor.instant(now)))
            .update()
    }

    override fun list(): List<Sighting> =
        jdbc
            .sql("select kind, name, tokens, last_seen_at, updated_at from eolent_identity_group_sighting")
            .query { rs, _ ->
                Sighting(
                    rs.getString("kind"),
                    rs.getString("name"),
                    rs.getLong("tokens"),
                    vendor.instant(rs, "last_seen_at"),
                    checkNotNull(vendor.instant(rs, "updated_at")),
                )
            }.list()

    override fun ensureSince(now: Instant): Instant {
        existingSince()?.let { return it }
        try {
            jdbc
                .sql("insert into eolent_identity_group_sighting (kind, name, tokens, last_seen_at, updated_at) values (?, ?, ?, ?, ?)")
                .params(listOf(SightingKinds.SINCE, "", 0L, vendor.instant(now), vendor.instant(now)))
                .update()
            return now
        } catch (failure: DataIntegrityViolationException) {
            // A parallel first call (another instance) wrote it: read what it recorded.
            if (UniqueViolations.read(failure) == null) throw failure
            return checkNotNull(existingSince())
        }
    }

    private fun existingSince(): Instant? =
        jdbc
            .sql("select last_seen_at from eolent_identity_group_sighting where kind = ? and name = ?")
            .params(listOf(SightingKinds.SINCE, ""))
            .query { rs, _ -> vendor.instant(rs, "last_seen_at") }
            .list()
            .firstOrNull()

    override fun prune(cutoff: Instant): Int =
        jdbc
            .sql("delete from eolent_identity_group_sighting where kind <> ? and updated_at < ?")
            .params(listOf(SightingKinds.SINCE, vendor.instant(cutoff)))
            .update()
}
