package com.eolentislabs.eolent.webhooks.application

import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A webhook subscription (hub `spec/events.md` section 9); [tenantId] is null for a host subscription. */
public data class Subscription(
    val id: UUID,
    val tenantId: UUID?,
    val url: String,
    /** Exact event types, or prefixes ending in `.*`. */
    val eventTypes: List<String>,
    val active: Boolean,
    /** The signing secret, protected with the key ring; never returned after its creation. */
    val secretProtected: String,
    val secretSetAt: Instant,
    /** The secret before the last rotation, valid until [previousSecretUntil]. */
    val previousSecretProtected: String?,
    val previousSecretUntil: Instant?,
    /** The first failed attempt after the last success (or creation, or reactivation); null while deliveries succeed. */
    val failingSince: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val version: Int,
) {
    val tenantKey: UUID get() = tenantKey(tenantId)

    /** Whether this subscription takes events of [type]. */
    public fun matches(type: String): Boolean =
        eventTypes.any { it == type || (it.endsWith(".*") && type.startsWith(it.removeSuffix("*"))) }

    public companion object {
        /** The tenant key of host subscriptions and their deliveries: never NULL, like the runs of host jobs. */
        public val HOST_KEY: UUID = UUID(0, 0)

        public fun tenantKey(tenantId: UUID?): UUID = tenantId ?: HOST_KEY
    }
}

/** The state of a delivery. */
public enum class DeliveryStatus(
    public val wireName: String,
) {
    /** Waiting for its next attempt. */
    PENDING("pending"),

    /** An attempt is being made. */
    DELIVERING("delivering"),

    /** A receiver answered 2xx. */
    SUCCEEDED("succeeded"),

    /** Every attempt of the retry period failed; only a resend tries again. */
    FAILED("failed"),
    ;

    public companion object {
        public fun fromWireName(value: String): DeliveryStatus? = entries.firstOrNull { it.wireName == value }
    }
}

/** One event for one subscription, with its attempts. */
public data class Delivery(
    val id: UUID,
    val subscriptionId: UUID,
    val tenantId: UUID?,
    val eventId: UUID,
    val eventType: String,
    /** The event as published, in the JSON structured mode: the request body. */
    val eventJson: String,
    val status: DeliveryStatus,
    val attempts: Int,
    val createdAt: Instant,
    val firstAttemptAt: Instant? = null,
    val lastAttemptAt: Instant? = null,
    val nextAttemptAt: Instant? = null,
    val lastStatus: Int? = null,
    val lastError: String? = null,
) {
    val tenantKey: UUID get() = Subscription.tenantKey(tenantId)
}

/** The position after which a page of deliveries starts: newest first. */
public data class DeliveryPosition(
    val createdAt: Instant,
    val id: UUID,
)

/** A page of deliveries. */
public data class DeliveryPage(
    val items: List<Delivery>,
    val hasMore: Boolean,
)

/** The settings of deliveries (hub `spec/events.md` section 9). */
public data class WebhookOptions(
    /** How long a rotated secret stays valid next to the new one. */
    val rotationOverlap: Duration = Duration.ofHours(DEFAULT_OVERLAP_HOURS),
    /** A failing delivery is retried for this long from its first attempt (at least 24 hours). */
    val retryPeriod: Duration = Duration.ofDays(DEFAULT_PERIOD_DAYS),
    /** A subscription whose every attempt failed for this long is set inactive. */
    val pausePeriod: Duration = Duration.ofDays(DEFAULT_PERIOD_DAYS),
    /** One request; a receiver slower than this failed. */
    val requestTimeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
    /** The first wait before a retry; it doubles, at most [maxRetryDelay]. */
    val firstRetryDelay: Duration = Duration.ofSeconds(DEFAULT_FIRST_RETRY_SECONDS),
    val maxRetryDelay: Duration = Duration.ofHours(1),
    /** Deliveries in flight at once on an instance; at most one per subscription. */
    val maxInFlight: Int = DEFAULT_IN_FLIGHT,
    /** Delivered and failed deliveries older than this are removed by `Webhooks.Deliveries.Prune`. */
    val retention: Duration = Duration.ofDays(DEFAULT_RETENTION_DAYS),
) {
    init {
        require(
            retryPeriod >= Duration.ofHours(MIN_RETRY_HOURS),
        ) { "Deliveries are retried for at least 24 hours (spec/events.md section 9)." }
        // A shorter retry period would leave a window without attempts that the pause rule then counts as failing.
        require(retryPeriod >= pausePeriod) { "The retry period ($retryPeriod) must not be shorter than the pause period ($pausePeriod)." }
    }

    /** The wait after the [attempt]-th failed attempt: doubling from [firstRetryDelay], at most [maxRetryDelay]. */
    public fun retryDelay(attempt: Int): Duration {
        val factor = 1L shl (attempt - 1).coerceIn(0, MAX_DOUBLINGS)
        return if (firstRetryDelay > maxRetryDelay.dividedBy(factor)) maxRetryDelay else firstRetryDelay.multipliedBy(factor)
    }

    private companion object {
        const val DEFAULT_OVERLAP_HOURS = 24L
        const val DEFAULT_PERIOD_DAYS = 3L
        const val DEFAULT_TIMEOUT_SECONDS = 15L
        const val DEFAULT_FIRST_RETRY_SECONDS = 30L
        const val DEFAULT_IN_FLIGHT = 16
        const val DEFAULT_RETENTION_DAYS = 30L
        const val MIN_RETRY_HOURS = 24L
        const val MAX_DOUBLINGS = 20
    }
}

/** Standard Webhooks signing (hub ADR 0021 decision 3). */
public object WebhookSignatures {
    private const val SECRET_BYTES = 32
    private const val PREFIX = "whsec_"

    /** A new signing secret: 32 random bytes as `whsec_<base64>`. */
    public fun newSecret(): String =
        PREFIX + Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES).also(java.security.SecureRandom()::nextBytes))

    /**
     * The `webhook-signature` header: `v1,<base64 HMAC-SHA256 of id.timestamp.body>` for each of [secrets], the current one
     * first, separated by spaces.
     */
    public fun signature(
        id: String,
        timestamp: Long,
        body: ByteArray,
        secrets: List<String>,
    ): String =
        secrets.joinToString(" ") { secret ->
            val key = Base64.getDecoder().decode(secret.removePrefix(PREFIX))
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            "v1," + Base64.getEncoder().encodeToString(mac.doFinal("$id.$timestamp.".toByteArray() + body))
        }
}

/**
 * The subscriptions and deliveries. The API's reads and writes always name the tenant key (tenant and host rows share the
 * tables); the subscriber and the dispatcher read across tenants on purpose, each delivery then bound to its own.
 */
@Suppress("TooManyFunctions") // The store of the operations, the outbox subscriber and the dispatcher over the same rows.
public interface WebhookStore {
    public fun subscriptions(tenantKey: UUID): List<Subscription>

    public fun subscription(
        id: UUID,
        tenantKey: UUID,
    ): Subscription?

    /** A subscription of any tenant: for the dispatcher. */
    public fun subscriptionById(id: UUID): Subscription?

    public fun insert(subscription: Subscription)

    /** Saves [subscription] when its row still has [expectedVersion]; false when it changed meanwhile. */
    public fun update(
        subscription: Subscription,
        expectedVersion: Int,
    ): Boolean

    /** Writes the secrets of a rotated [subscription]; conditional on [expectedVersion], like [update]. */
    public fun updateSecrets(
        subscription: Subscription,
        expectedVersion: Int,
    ): Boolean

    /** Deletes the subscription and its deliveries; false when there is none. */
    public fun delete(
        id: UUID,
        tenantKey: UUID,
    ): Boolean

    /** The active subscriptions of [tenantKey]: the outbox subscriber's targets. */
    public fun active(tenantKey: UUID): List<Subscription>

    /** Inserts [delivery]; false when the subscription has a delivery of that event already. */
    public fun insertDelivery(delivery: Delivery): Boolean

    public fun deliveries(
        tenantKey: UUID,
        subscriptionIds: Set<UUID>,
        statuses: Set<DeliveryStatus>,
        limit: Int,
        after: DeliveryPosition?,
    ): DeliveryPage

    public fun delivery(
        id: UUID,
        tenantKey: UUID,
    ): Delivery?

    /**
     * Queues the delivery again (pending now, a new retry period), with the same event and so the same `webhook-id`.
     * During an attempt the delivery stays "delivering" and is queued when that attempt ends or is released, whatever
     * its outcome; more resends during one attempt add one delivery.
     */
    public fun resend(
        id: UUID,
        tenantKey: UUID,
        now: Instant,
    ): Delivery?

    /**
     * Pending deliveries due at [now] whose subscription is active and has none in flight: the earliest of each
     * subscription only, so [limit] counts subscriptions.
     */
    public fun due(
        now: Instant,
        limit: Int,
    ): List<Delivery>

    /**
     * Takes [delivery] for an attempt (pending to delivering), conditional on its status and attempts, and only while no
     * other delivery of its subscription is in flight on any instance (the subscription's in-flight mark, taken first).
     */
    public fun take(
        delivery: Delivery,
        now: Instant,
    ): Boolean

    /**
     * Ends the attempt that [take] started at [startedAt]: delivered, pending again at [nextAttemptAt], or failed when it is
     * null and [delivered] is false. False when that attempt is no longer the delivery's (it was released, and perhaps taken
     * again by another attempt, which this end must not close). After a [resend] during the attempt, the delivery is
     * pending again at the time of the resend instead, with no attempts counted; the attempt's status and error are kept.
     */
    @Suppress("LongParameterList")
    public fun finish(
        delivery: Delivery,
        startedAt: Instant,
        delivered: Boolean,
        status: Int?,
        error: String?,
        nextAttemptAt: Instant?,
        now: Instant,
    ): Boolean

    /** Attempts of an instance that stopped: delivering since before [before], pending again, and their marks cleared. */
    public fun release(before: Instant): Int

    /** Marks the subscription failing since [now] unless it is already; clears it after a success. */
    public fun setFailing(
        subscriptionId: UUID,
        since: Instant?,
    )

    /** Sets the subscription inactive; false when it was not active. */
    public fun pause(
        subscriptionId: UUID,
        now: Instant,
    ): Boolean

    /** Drops every previous secret whose overlap after a rotation has ended at [now]; the number dropped. */
    public fun dropEndedSecrets(now: Instant): Int

    /** Deletes ended deliveries older than [before], at most [limit]. */
    public fun prune(
        before: Instant,
        limit: Int,
    ): Int
}
