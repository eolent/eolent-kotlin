package com.eolentislabs.eolent.webhooks.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.webhooks.application.Delivery
import com.eolentislabs.eolent.webhooks.application.DeliveryPage
import com.eolentislabs.eolent.webhooks.application.DeliveryPosition
import com.eolentislabs.eolent.webhooks.application.DeliveryStatus
import com.eolentislabs.eolent.webhooks.application.Subscription
import com.eolentislabs.eolent.webhooks.application.WebhookStore
import org.springframework.dao.ConcurrencyFailureException
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

internal fun JdbcClient.StatementSpec.args(vararg values: Any?): JdbcClient.StatementSpec = params(values.toList())

/**
 * The webhook tables on PostgreSQL and MySQL. Tenant and host rows share them under a tenant key, so every read of the
 * API names it; the dispatcher's scans read across tenants on purpose. A delivery's attempt is taken and ended by
 * conditional updates on its status and attempts, like a job's run.
 */
@Suppress("TooManyFunctions")
public class JdbcWebhookStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : WebhookStore {
    private val json = JsonMapper.builder().build()

    override fun subscriptions(tenantKey: UUID): List<Subscription> =
        jdbc
            .sql("$SUBSCRIPTION where tenant_key = ? order by created_at, id")
            .args(vendor.uuid(tenantKey))
            .query { rs, _ -> subscription(rs) }
            .list()

    override fun subscription(
        id: UUID,
        tenantKey: UUID,
    ): Subscription? =
        jdbc
            .sql("$SUBSCRIPTION where id = ? and tenant_key = ?")
            .args(vendor.uuid(id), vendor.uuid(tenantKey))
            .query { rs, _ -> subscription(rs) }
            .optional()
            .orElse(null)

    override fun subscriptionById(id: UUID): Subscription? =
        jdbc
            .sql("$SUBSCRIPTION where id = ?")
            .args(vendor.uuid(id))
            .query { rs, _ -> subscription(rs) }
            .optional()
            .orElse(null)

    override fun insert(subscription: Subscription) {
        jdbc
            .sql(
                "insert into eolent_webhook_subscription (id, tenant_key, url, event_types, active, secret_protected, secret_set_at, " +
                    "previous_secret_protected, previous_secret_until, failing_since, created_at, updated_at, version) " +
                    "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).args(
                vendor.uuid(subscription.id),
                vendor.uuid(subscription.tenantKey),
                subscription.url,
                json.writeValueAsString(subscription.eventTypes),
                subscription.active,
                subscription.secretProtected,
                at(subscription.secretSetAt),
                subscription.previousSecretProtected,
                at(subscription.previousSecretUntil),
                at(subscription.failingSince),
                at(subscription.createdAt),
                at(subscription.updatedAt),
                subscription.version,
            ).update()
    }

    override fun update(
        subscription: Subscription,
        expectedVersion: Int,
    ): Boolean =
        jdbc
            .sql(
                // The secrets are not written here: a change read before the re-encryption job rewrote them would put the old
                // protected text back. Rotation writes them ([updateSecrets]).
                "update eolent_webhook_subscription set url = ?, event_types = ?, active = ?, failing_since = ?, updated_at = ?, " +
                    "version = ? " +
                    "where id = ? and tenant_key = ? and version = ?",
            ).args(
                subscription.url,
                json.writeValueAsString(subscription.eventTypes),
                subscription.active,
                at(subscription.failingSince),
                at(subscription.updatedAt),
                subscription.version,
                vendor.uuid(subscription.id),
                vendor.uuid(subscription.tenantKey),
                expectedVersion,
            ).update() == 1

    override fun updateSecrets(
        subscription: Subscription,
        expectedVersion: Int,
    ): Boolean =
        jdbc
            .sql(
                "update eolent_webhook_subscription set secret_protected = ?, secret_set_at = ?, previous_secret_protected = ?, " +
                    "previous_secret_until = ?, updated_at = ?, version = ? where id = ? and tenant_key = ? and version = ?",
            ).args(
                subscription.secretProtected,
                at(subscription.secretSetAt),
                subscription.previousSecretProtected,
                at(subscription.previousSecretUntil),
                at(subscription.updatedAt),
                subscription.version,
                vendor.uuid(subscription.id),
                vendor.uuid(subscription.tenantKey),
                expectedVersion,
            ).update() == 1

    override fun delete(
        id: UUID,
        tenantKey: UUID,
    ): Boolean {
        val args = arrayOf(vendor.uuid(id), vendor.uuid(tenantKey))
        jdbc.sql("delete from eolent_webhook_delivery where subscription_id = ? and tenant_key = ?").args(*args).update()
        return jdbc.sql("delete from eolent_webhook_subscription where id = ? and tenant_key = ?").args(*args).update() == 1
    }

    override fun active(tenantKey: UUID): List<Subscription> =
        jdbc
            .sql("$SUBSCRIPTION where tenant_key = ? and active = ?")
            .args(vendor.uuid(tenantKey), true)
            .query { rs, _ -> subscription(rs) }
            .list()

    override fun insertDelivery(delivery: Delivery): Boolean =
        try {
            jdbc
                .sql(
                    "insert into eolent_webhook_delivery (id, subscription_id, tenant_key, event_id, event_type, event_json, status, " +
                        "attempts, created_at, next_attempt_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ).args(
                    vendor.uuid(delivery.id),
                    vendor.uuid(delivery.subscriptionId),
                    vendor.uuid(delivery.tenantKey),
                    vendor.uuid(delivery.eventId),
                    delivery.eventType,
                    delivery.eventJson,
                    delivery.status.wireName,
                    delivery.attempts,
                    at(delivery.createdAt),
                    at(delivery.nextAttemptAt),
                ).update()
            true
        } catch (exception: DataIntegrityViolationException) {
            UniqueViolations.read(exception) ?: throw exception
            false
        }

    override fun deliveries(
        tenantKey: UUID,
        subscriptionIds: Set<UUID>,
        statuses: Set<DeliveryStatus>,
        limit: Int,
        after: DeliveryPosition?,
    ): DeliveryPage {
        val where = mutableListOf("tenant_key = ?")
        val args = mutableListOf<Any?>(vendor.uuid(tenantKey))
        if (subscriptionIds.isNotEmpty()) {
            where += "subscription_id in (${subscriptionIds.joinToString { "?" }})"
            args.addAll(subscriptionIds.map { vendor.uuid(it) })
        }
        if (statuses.isNotEmpty()) {
            where += "status in (${statuses.joinToString { "?" }})"
            args.addAll(statuses.map { it.wireName })
        }
        after?.let {
            where += "(created_at < ? or (created_at = ? and id < ?))"
            args.addAll(listOf(at(it.createdAt), at(it.createdAt), vendor.uuid(it.id)))
        }
        val rows =
            jdbc
                .sql("$DELIVERY where ${where.joinToString(" and ")} order by created_at desc, id desc limit ?")
                .args(*(args + (limit + 1)).toTypedArray())
                .query { rs, _ -> delivery(rs) }
                .list()
        return DeliveryPage(rows.take(limit), rows.size > limit)
    }

    override fun delivery(
        id: UUID,
        tenantKey: UUID,
    ): Delivery? =
        jdbc
            .sql("$DELIVERY where id = ? and tenant_key = ?")
            .args(vendor.uuid(id), vendor.uuid(tenantKey))
            .query { rs, _ -> delivery(rs) }
            .optional()
            .orElse(null)

    override fun resend(
        id: UUID,
        tenantKey: UUID,
        now: Instant,
    ): Delivery? {
        // A resend starts over: its own retry period and backoff from the first wait. During an attempt the row stays with
        // that attempt (its status and count, which its end is conditional on) and only records the wish: no time of a first
        // attempt, which every taken delivery has. The end of the attempt, or its stale release, then queues it again. One
        // statement, so it cannot fall between the two ends.
        jdbc
            .sql(
                "update eolent_webhook_delivery set status = case when status = ? then status else ? end, " +
                    "attempts = case when status = ? then attempts else 0 end, first_attempt_at = null, next_attempt_at = ? " +
                    "where id = ? and tenant_key = ?",
            ).args(
                DeliveryStatus.DELIVERING.wireName,
                DeliveryStatus.PENDING.wireName,
                DeliveryStatus.DELIVERING.wireName,
                at(now),
                vendor.uuid(id),
                vendor.uuid(tenantKey),
            ).update()
        return delivery(id, tenantKey)
    }

    override fun due(
        now: Instant,
        limit: Int,
    ): List<Delivery> =
        jdbc
            .sql(
                "$DELIVERY d where d.status = ? and d.next_attempt_at <= ? " +
                    "and exists (select 1 from eolent_webhook_subscription s where s.id = d.subscription_id and s.active = ?) " +
                    "and not exists (select 1 from eolent_webhook_delivery o " +
                    "where o.subscription_id = d.subscription_id and o.status = ?) " +
                    // Only the earliest pending delivery of each subscription: the limit counts subscriptions, so one with
                    // a backlog does not fill a round, and a subscription's deliveries go in their order.
                    "and not exists (select 1 from eolent_webhook_delivery e where e.subscription_id = d.subscription_id " +
                    "and e.status = ? and (e.next_attempt_at < d.next_attempt_at " +
                    "or (e.next_attempt_at = d.next_attempt_at and e.id < d.id))) " +
                    "order by d.next_attempt_at, d.id limit ?",
            ).args(
                DeliveryStatus.PENDING.wireName,
                at(now),
                true,
                DeliveryStatus.DELIVERING.wireName,
                DeliveryStatus.PENDING.wireName,
                limit,
            ).query { rs, _ -> delivery(rs) }
            .list()

    override fun take(
        delivery: Delivery,
        now: Instant,
    ): Boolean {
        // The subscription's mark first: of two instances that both found no delivery in flight, one gets it.
        val marked =
            retryingDeadlocks {
                jdbc
                    .sql(
                        "update eolent_webhook_subscription set in_flight_delivery_id = ?, in_flight_since = ? " +
                            "where id = ? and in_flight_delivery_id is null",
                    ).args(vendor.uuid(delivery.id), at(now), vendor.uuid(delivery.subscriptionId))
                    .update() == 1
            }
        if (!marked) return false
        // Neither a failure nor a lost race may leave the mark: the next attempt of the subscription would wait for the
        // stale release.
        var taken = false
        try {
            taken =
                retryingDeadlocks {
                    jdbc
                        .sql(
                            "update eolent_webhook_delivery set status = ?, last_attempt_at = ?, " +
                                "first_attempt_at = coalesce(first_attempt_at, ?) " +
                                "where id = ? and status = ? and attempts = ?",
                        ).args(
                            DeliveryStatus.DELIVERING.wireName,
                            at(now),
                            at(now),
                            vendor.uuid(delivery.id),
                            DeliveryStatus.PENDING.wireName,
                            delivery.attempts,
                        ).update() == 1
                }
        } finally {
            if (!taken) {
                val _ = runCatching { retryingDeadlocks { unmark(delivery) } }
            }
        }
        return taken
    }

    // A deadlock or serialization failure rolls the statement back; these statements are conditional, so a repeat is safe.
    private fun <T> retryingDeadlocks(action: () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return action()
            } catch (failure: ConcurrencyFailureException) {
                if (attempt >= DEADLOCK_ATTEMPTS) throw failure
                Thread.sleep(DEADLOCK_PAUSE_MILLIS * attempt)
                attempt++
            }
        }
    }

    private fun unmark(delivery: Delivery) {
        jdbc
            .sql(
                "update eolent_webhook_subscription set in_flight_delivery_id = null, in_flight_since = null " +
                    "where id = ? and in_flight_delivery_id = ?",
            ).args(vendor.uuid(delivery.subscriptionId), vendor.uuid(delivery.id))
            .update()
    }

    override fun finish(
        delivery: Delivery,
        startedAt: Instant,
        delivered: Boolean,
        status: Int?,
        error: String?,
        nextAttemptAt: Instant?,
        now: Instant,
    ): Boolean {
        val next =
            when {
                delivered -> DeliveryStatus.SUCCEEDED
                nextAttemptAt != null -> DeliveryStatus.PENDING
                else -> DeliveryStatus.FAILED
            }
        // A deadlock victim's statement is rolled back whole, and the conditions make a repeat safe (the attempt counter
        // is part of them), so it is repeated: an end that is lost leaves the delivery "delivering" and the subscription
        // marked until the stale release, a minute later.
        val ended =
            retryingDeadlocks {
                jdbc
                    .sql(
                        // No time of a first attempt: a resend arrived during this attempt (see resend), which wins over
                        // whatever the attempt would leave. Its status and error are recorded all the same.
                        "update eolent_webhook_delivery set status = case when first_attempt_at is null then ? else ? end, " +
                            "attempts = case when first_attempt_at is null then 0 else attempts + 1 end, " +
                            "last_status = ?, last_error = ?, " +
                            "next_attempt_at = case when first_attempt_at is null then next_attempt_at else ? end " +
                            "where id = ? and status = ? and attempts = ? and last_attempt_at = ?",
                    ).args(
                        DeliveryStatus.PENDING.wireName,
                        next.wireName,
                        status,
                        error?.take(MAX_ERROR),
                        at(nextAttemptAt),
                        vendor.uuid(delivery.id),
                        DeliveryStatus.DELIVERING.wireName,
                        delivery.attempts,
                        at(startedAt),
                    ).update() == 1
            }
        // The mark goes with the attempt. The end is conditional on the status, the attempt count and the start of the
        // attempt (last_attempt_at, set by take), so the end of an attempt that was released changes nothing, also when the
        // delivery was taken again before the late end: the new attempt has the same count but another start.
        // The end is committed by now: a mark that cannot be cleared is not a lost end. It is left for the stale release (a
        // mark older than the release period whose delivery is not in flight), the same recovery as for an instance that
        // stopped, and the caller records the outcome as usual.
        if (ended) {
            try {
                retryingDeadlocks { unmark(delivery) }
            } catch (failure: DataAccessException) {
                logger.log(
                    System.Logger.Level.WARNING,
                    "The mark of subscription ${delivery.subscriptionId} was not cleared after delivery ${delivery.id} ended; " +
                        "the stale release will clear it",
                    failure,
                )
            }
        }
        return ended
    }

    override fun release(before: Instant): Int {
        // The stale rows (at most a batch a round, the rest the next round: a long outage cannot hold the loop) are found by
        // a read that takes no locks and released one by one by their keys. One statement that
        // scanned the status index would lock index entries before rows, the order opposite to an attempt's end (the row
        // by its key, then the entries of the columns it changes), and a round runs this statement every few milliseconds:
        // the two deadlocked, and the end of an attempt was lost.
        val stale =
            jdbc
                .sql("select id from eolent_webhook_delivery where status = ? and last_attempt_at < ? limit ?")
                .args(DeliveryStatus.DELIVERING.wireName, at(before), RELEASE_BATCH)
                .query { rs, _ -> checkNotNull(vendor.uuid(rs, "id")) }
                .list()
        var released = 0
        for (id in stale) {
            released +=
                retryingDeadlocks {
                    jdbc
                        // A resend that arrived during the released attempt starts over, like after its end.
                        .sql(
                            "update eolent_webhook_delivery set status = ?, " +
                                "attempts = case when first_attempt_at is null then 0 else attempts end " +
                                "where id = ? and status = ? and last_attempt_at < ?",
                        ).args(DeliveryStatus.PENDING.wireName, vendor.uuid(id), DeliveryStatus.DELIVERING.wireName, at(before))
                        .update()
                }
        }
        // Marks older than [before] whose delivery is not in flight: of released attempts, or of an instance that stopped
        // between the mark and the take.
        val marked =
            jdbc
                .sql("select id from eolent_webhook_subscription where in_flight_since < ? limit ?")
                .args(at(before), RELEASE_BATCH)
                .query { rs, _ -> checkNotNull(vendor.uuid(rs, "id")) }
                .list()
        for (id in marked) {
            retryingDeadlocks {
                jdbc
                    .sql(
                        "update eolent_webhook_subscription set in_flight_delivery_id = null, in_flight_since = null " +
                            "where id = ? and in_flight_since < ? and not exists (select 1 from eolent_webhook_delivery d " +
                            "where d.id = eolent_webhook_subscription.in_flight_delivery_id and d.status = ?)",
                    ).args(vendor.uuid(id), at(before), DeliveryStatus.DELIVERING.wireName)
                    .update()
            }
        }
        return released
    }

    override fun setFailing(
        subscriptionId: UUID,
        since: Instant?,
    ) {
        if (since == null) {
            jdbc.sql("update eolent_webhook_subscription set failing_since = null where id = ?").args(vendor.uuid(subscriptionId)).update()
        } else {
            jdbc
                .sql("update eolent_webhook_subscription set failing_since = ? where id = ? and failing_since is null")
                .args(at(since), vendor.uuid(subscriptionId))
                .update()
        }
    }

    override fun pause(
        subscriptionId: UUID,
        now: Instant,
    ): Boolean =
        jdbc
            .sql("update eolent_webhook_subscription set active = ?, updated_at = ?, version = version + 1 where id = ? and active = ?")
            .args(false, at(now), vendor.uuid(subscriptionId), true)
            .update() == 1

    override fun dropEndedSecrets(now: Instant): Int =
        jdbc
            .sql(
                "update eolent_webhook_subscription set previous_secret_protected = null, previous_secret_until = null, " +
                    "version = version + 1 where previous_secret_protected is not null " +
                    "and (previous_secret_until is null or previous_secret_until <= ?)",
            ).args(at(now))
            .update()

    override fun prune(
        before: Instant,
        limit: Int,
    ): Int {
        val ids =
            jdbc
                .sql("select id from eolent_webhook_delivery where status in (?, ?) and created_at < ? order by id limit ?")
                .args(DeliveryStatus.SUCCEEDED.wireName, DeliveryStatus.FAILED.wireName, at(before), limit)
                .query { rs, _ -> vendor.uuid(rs, "id") }
                .list()
        if (ids.isEmpty()) return 0
        return jdbc
            .sql("delete from eolent_webhook_delivery where id in (${ids.joinToString { "?" }})")
            .args(*ids.map { vendor.uuid(it) }.toTypedArray())
            .update()
    }

    private fun at(instant: Instant?): Any? = vendor.instant(instant?.truncatedTo(ChronoUnit.MICROS))

    private fun subscription(rs: ResultSet): Subscription {
        val key = checkNotNull(vendor.uuid(rs, "tenant_key"))
        return Subscription(
            id = checkNotNull(vendor.uuid(rs, "id")),
            tenantId = key.takeIf { it != Subscription.HOST_KEY },
            url = rs.getString("url"),
            eventTypes = json.readTree(rs.getString("event_types")).values().map { it.stringValue() },
            active = rs.getBoolean("active"),
            secretProtected = rs.getString("secret_protected"),
            secretSetAt = checkNotNull(vendor.instant(rs, "secret_set_at")),
            previousSecretProtected = rs.getString("previous_secret_protected"),
            previousSecretUntil = vendor.instant(rs, "previous_secret_until"),
            failingSince = vendor.instant(rs, "failing_since"),
            createdAt = checkNotNull(vendor.instant(rs, "created_at")),
            updatedAt = checkNotNull(vendor.instant(rs, "updated_at")),
            version = rs.getInt("version"),
        )
    }

    private fun delivery(rs: ResultSet): Delivery {
        val key = checkNotNull(vendor.uuid(rs, "tenant_key"))
        return Delivery(
            id = checkNotNull(vendor.uuid(rs, "id")),
            subscriptionId = checkNotNull(vendor.uuid(rs, "subscription_id")),
            tenantId = key.takeIf { it != Subscription.HOST_KEY },
            eventId = checkNotNull(vendor.uuid(rs, "event_id")),
            eventType = rs.getString("event_type"),
            eventJson = rs.getString("event_json"),
            status = checkNotNull(DeliveryStatus.fromWireName(rs.getString("status"))),
            attempts = rs.getInt("attempts"),
            createdAt = checkNotNull(vendor.instant(rs, "created_at")),
            firstAttemptAt = vendor.instant(rs, "first_attempt_at"),
            lastAttemptAt = vendor.instant(rs, "last_attempt_at"),
            nextAttemptAt = vendor.instant(rs, "next_attempt_at"),
            lastStatus = rs.getInt("last_status").takeUnless { rs.wasNull() },
            lastError = rs.getString("last_error"),
        )
    }

    private companion object {
        const val MAX_ERROR = 500
        private val logger = System.getLogger(JdbcWebhookStore::class.java.name)
        const val DEADLOCK_ATTEMPTS = 4
        const val RELEASE_BATCH = 100
        const val DEADLOCK_PAUSE_MILLIS = 20L
        const val SUBSCRIPTION =
            "select id, tenant_key, url, event_types, active, secret_protected, secret_set_at, previous_secret_protected, " +
                "previous_secret_until, failing_since, created_at, updated_at, version from eolent_webhook_subscription"
        const val DELIVERY =
            "select id, subscription_id, tenant_key, event_id, event_type, event_json, status, attempts, created_at, first_attempt_at, " +
                "last_attempt_at, next_attempt_at, last_status, last_error from eolent_webhook_delivery"
    }
}
