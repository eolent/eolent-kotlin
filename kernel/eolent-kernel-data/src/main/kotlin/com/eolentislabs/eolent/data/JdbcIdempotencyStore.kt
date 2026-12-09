package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.idempotency.IdempotencyConflictException
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyLimits
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyRecord
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyResponse
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The [IdempotencyStore] over the `eolent_idempotency` table (hub `spec/api-conventions.md` section 7). A key belongs to a
 * subject (the caller in its tenant, which the web layer puts into the subject), and the unique index on subject and key
 * is what makes two concurrent requests with the same key safe: only one commit wins.
 *
 * A claim is held for the request until its unit of work ([JpaUnitOfWork]) commits, which saves it in the same
 * transaction as the work: a request that did not commit leaves no claim. The loser of a race gets
 * [IdempotencyConflictException] from its commit and is answered from the winner. [complete] then stores the response,
 * and [release] removes a claim whose request did not end in a success, each in a statement of its own.
 *
 * The claim lives with the request's thread from [claim] until [complete] or [release] (the web layer always calls one of
 * them, or answers from the winner after a lost commit, which leaves nothing behind). A new [claim] starts afresh.
 */
public class JdbcIdempotencyStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
    private val ids: IdGenerator,
    private val clock: Clock,
) : IdempotencyStore {
    /** A claim of this request, saved by the unit of work. */
    internal class Claim(
        val id: UUID,
        val subject: String,
        val key: String,
        val requestHash: String,
        /** How long the completed response is kept at least. */
        val retainFor: Duration = IdempotencyLimits.RESPONSE_LIFETIME,
    )

    private class Held {
        val pending = mutableListOf<Claim>()
        val committed = mutableMapOf<Pair<String, String>, Claim>()
    }

    private val held = ThreadLocal<Held>()

    override fun find(
        subject: String,
        key: String,
    ): IdempotencyRecord? =
        jdbc
            .sql(
                "select request_hash, completed, status, content_type, location, etag, body from eolent_idempotency " +
                    "where subject = ? and idem_key = ? and expires_at > ?",
            ).args(subject, key, vendor.instant(clock.instant()))
            .query { rs, _ ->
                val response =
                    if (rs.getBoolean("completed")) {
                        IdempotencyResponse(
                            rs.getInt("status"),
                            rs.getString("content_type"),
                            rs.getString("location"),
                            rs.getString("etag"),
                            rs.getBytes("body") ?: ByteArray(0),
                        )
                    } else {
                        null
                    }
                IdempotencyRecord(rs.getString("request_hash"), response)
            }.optional()
            .orElse(null)

    override fun claim(
        subject: String,
        key: String,
        requestHash: String,
    ) {
        held.set(Held().apply { pending += Claim(ids.next(), subject, key, requestHash) })
    }

    override fun claim(
        subject: String,
        key: String,
        requestHash: String,
        retainFor: Duration,
    ) {
        held.set(
            Held().apply {
                pending +=
                    Claim(ids.next(), subject, key, requestHash, maxOf(retainFor, IdempotencyLimits.RESPONSE_LIFETIME))
            },
        )
    }

    override fun complete(
        subject: String,
        key: String,
        response: IdempotencyResponse,
    ): Boolean {
        val claim = held.get()?.committed?.get(subject to key)
        held.remove()
        if (claim == null) return false
        val updated =
            jdbc
                .sql(
                    "update eolent_idempotency set completed = ?, status = ?, content_type = ?, location = ?, etag = ?, body = ?, " +
                        "expires_at = ? where id = ?",
                ).args(
                    true,
                    response.status,
                    response.contentType,
                    response.location,
                    response.etag,
                    response.body,
                    // The claim's own retention when it is longer (an incoming webhook's 7 days), never shorter.
                    vendor.instant(clock.instant() + claim.retainFor),
                    vendor.uuid(claim.id),
                ).update()
        return updated == 1
    }

    override fun release(
        subject: String,
        key: String,
    ) {
        val claim = held.get()?.committed?.get(subject to key)
        held.remove()
        if (claim == null) return
        jdbc.sql("delete from eolent_idempotency where id = ? and completed = ?").args(vendor.uuid(claim.id), false).update()
    }

    /**
     * Saves the claims of this thread's request in the active transaction; called by the unit of work before its commit.
     * A row of the same key that has expired is removed first, so an old key can be used again. When another request holds
     * the key (the unique index refuses the claim, after its transaction committed), throws
     * [IdempotencyConflictException]: the work of this request is rolled back with the transaction.
     *
     * @return what was saved, for [saved] after the commit or [restore] after a failed one.
     */
    internal fun saveClaims(): List<Claim> {
        val state = held.get() ?: return emptyList()
        val claims = state.pending.toList()
        state.pending.clear()
        val now = clock.instant()
        for (claim in claims) {
            jdbc
                .sql("delete from eolent_idempotency where subject = ? and idem_key = ? and expires_at <= ?")
                .args(claim.subject, claim.key, vendor.instant(now))
                .update()
            try {
                jdbc
                    .sql(
                        "insert into eolent_idempotency (id, subject, idem_key, request_hash, completed, created_at, expires_at) " +
                            "values (?, ?, ?, ?, ?, ?, ?)",
                    ).args(
                        vendor.uuid(claim.id),
                        claim.subject,
                        claim.key,
                        claim.requestHash,
                        false,
                        vendor.instant(now),
                        vendor.instant(now + IdempotencyLimits.CLAIM_LIFETIME),
                    ).update()
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                if (UniqueViolations.read(failure)?.constraintName == KEY_CONSTRAINT) {
                    throw IdempotencyConflictException(cause = failure)
                }
                throw failure
            }
        }
        return claims
    }

    /** The claims [saveClaims] returned are committed: this request may now complete or release its key. */
    internal fun saved(claims: List<Claim>) {
        val state = held.get() ?: return
        for (claim in claims) state.committed[claim.subject to claim.key] = claim
    }

    /** The commit that saved [claims] failed and the attempt will be repeated: the next attempt saves them again. */
    internal fun restore(claims: List<Claim>) {
        held.get()?.pending?.addAll(0, claims)
    }

    /** The request will not commit its claims any more (its unit of work failed for good). */
    internal fun discardPending() {
        held.get()?.pending?.clear()
    }

    /** Deletes at most [batchSize] rows that expired before [now]; returns how many. */
    public fun pruneExpired(
        now: Instant,
        batchSize: Int,
    ): Int {
        val sql =
            when (vendor) {
                SqlVendor.MYSQL -> {
                    "delete from eolent_idempotency where expires_at <= ? order by expires_at limit ?"
                }

                SqlVendor.POSTGRESQL -> {
                    "delete from eolent_idempotency where id in (select id from eolent_idempotency where expires_at <= ? " +
                        "order by expires_at limit ?)"
                }
            }
        return jdbc.sql(sql).args(vendor.instant(now), batchSize).update()
    }

    internal companion object {
        const val KEY_CONSTRAINT = "uq_eolent_idempotency_key"
    }
}
