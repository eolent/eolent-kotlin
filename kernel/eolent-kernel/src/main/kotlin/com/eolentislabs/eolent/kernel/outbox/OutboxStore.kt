package com.eolentislabs.eolent.kernel.outbox

import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** An event waiting for delivery, as the store keeps it. */
public data class OutboxMessage(
    /** The event id; a redelivery keeps it. */
    val id: UUID,
    /** The event type, for filtering. */
    val type: String,
    /** The tenant, when the event has one. */
    val tenantId: UUID?,
    /** The envelope in the CloudEvents JSON structured mode ([EventEnvelope.toJson]). */
    val json: String,
    /** When the message was written. */
    val createdAt: Instant,
    /** How many deliveries failed so far. */
    val attempts: Int = 0,
) {
    public companion object {
        public fun of(
            envelope: EventEnvelope,
            now: Instant,
        ): OutboxMessage = OutboxMessage(envelope.id, envelope.type, envelope.context.tenantId, envelope.toJson(), now)
    }
}

/**
 * The dispatcher's view of the outbox table. Writing the messages is part of the unit of work's own save, so that it
 * shares the transaction; this interface only reads and marks them. Calls block; they run on virtual threads.
 */
public interface OutboxStore {
    /**
     * Up to [batchSize] messages due at [now], oldest first, that are neither delivered nor dead. A store need not
     * claim them: when several instances dispatch from one store they can deliver a message twice, which at-least-once
     * delivery allows. A store that wants to avoid that (`FOR UPDATE SKIP LOCKED`, a lease) claims the rows it returns.
     */
    public fun due(
        batchSize: Int,
        now: Instant,
    ): List<OutboxMessage>

    /** Every subscriber handled the message. */
    public fun markDelivered(
        id: UUID,
        at: Instant,
    )

    /**
     * A delivery failed with [reason]. The store saves [attempts] as the message's [OutboxMessage.attempts]: the dispatcher
     * counts them and decides the retry time and whether the message is dead. The message is due again at [retryAt], or
     * never when [dead].
     */
    public fun markFailed(
        id: UUID,
        attempts: Int,
        reason: String,
        retryAt: Instant,
        dead: Boolean,
    )

    /**
     * Deletes at most [batchSize] messages delivered before [deliveredBefore], oldest first, and returns how many. It
     * never deletes a waiting, failed or dead message: a dead one is kept for an operator however old it is. A store that
     * cannot prune keeps this default, which deletes nothing.
     */
    public fun pruneDelivered(
        deliveredBefore: Instant,
        batchSize: Int,
    ): Int = 0
}

/**
 * Handles delivered events of the [eventTypes] it names. Delivery is at least once, so a subscriber is idempotent: it
 * detects a repeat by `source` and `id` (hub `spec/events.md` section 5).
 */
public interface EventSubscriber {
    /** The event types it handles; [ALL_TYPES] for every one (the webhooks module's subscriber). */
    public val eventTypes: Set<String>

    /**
     * Handles one event. An exception makes the dispatcher deliver the whole message again, later, to every subscriber of
     * its type: a subscriber that already handled it gets it again.
     */
    public fun handle(envelope: EventEnvelope)

    public companion object {
        /** In [eventTypes]: every event type. */
        public const val ALL_TYPES: String = "*"
    }
}

/** Runs the delivery of an event to a subscriber in the event's context. */
public interface EventDeliveryScope {
    public fun <T> run(
        envelope: EventEnvelope,
        block: () -> T,
    ): T

    public companion object {
        /**
         * Sets the tenant context to the event's `tenantid` as system work, and to no tenant when it has none, so a
         * subscriber that needs a tenant fails instead of guessing one (hub `spec/events.md` section 5).
         */
        public val TENANT: EventDeliveryScope =
            object : EventDeliveryScope {
                override fun <T> run(
                    envelope: EventEnvelope,
                    block: () -> T,
                ): T {
                    // Not `?.let { ... } ?: ...`: a block that returns null would then run twice.
                    val tenantId = envelope.context.tenantId
                    return if (tenantId != null) TenantContext.inTenant(tenantId, block) else TenantContext.run(null, null, block)
                }
            }
    }
}

private const val DEFAULT_MAX_RETRY_MINUTES = 5L
private const val DEFAULT_RETAIN_DAYS = 7L

/**
 * Settings of the outbox dispatcher and pruning. How often rounds run belongs to the loop that runs them, which the
 * application provides.
 */
public data class OutboxOptions(
    /** Messages read per round. */
    val batchSize: Int = 50,
    /** A message that failed this many times is marked dead and left for an operator. */
    val maxAttempts: Int = 10,
    /** The wait after the first failure; it doubles with every failure. */
    val baseRetryDelay: Duration = Duration.ofSeconds(1),
    /** The longest wait between attempts. */
    val maxRetryDelay: Duration = Duration.ofMinutes(DEFAULT_MAX_RETRY_MINUTES),
    /** How long a delivered message is kept before pruning deletes it; zero or less keeps it for ever. */
    val retainDelivered: Duration = Duration.ofDays(DEFAULT_RETAIN_DAYS),
    /** How many delivered messages one delete removes. */
    val pruneBatchSize: Int = 500,
) {
    init {
        require(batchSize > 0 && maxAttempts > 0 && pruneBatchSize > 0) { "Batch sizes and the attempt limit are positive." }
        require(!baseRetryDelay.isNegative && maxRetryDelay >= baseRetryDelay) { "The retry delays are not negative, base <= max." }
    }
}
