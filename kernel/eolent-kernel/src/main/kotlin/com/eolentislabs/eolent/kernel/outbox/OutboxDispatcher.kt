package com.eolentislabs.eolent.kernel.outbox

import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.time.Clock
import java.time.Duration

/**
 * Delivers committed outbox messages to the in-process [EventSubscriber]s: at least once, with the same event id on a
 * redelivery, with exponential backoff, and with a limit after which a message is marked dead and kept for an operator,
 * never dropped (hub `spec/events.md` section 5, `spec/audit.md` section 1.1).
 *
 * One call of [dispatchDue] is one round; the application runs the rounds (a scheduled task woken after each commit).
 * Rounds must not overlap within one instance, and run outside any tenant or caller scope (a scheduler thread, not a
 * request thread): each delivery binds the event's own tenant.
 */
public class OutboxDispatcher(
    private val store: OutboxStore,
    subscribers: List<EventSubscriber>,
    private val options: OutboxOptions = OutboxOptions(),
    private val clock: Clock = Clock.systemUTC(),
    private val scope: EventDeliveryScope = EventDeliveryScope.TENANT,
) {
    private val subscribers: List<EventSubscriber> = subscribers.toList()
    private val logger: System.Logger = System.getLogger(OutboxDispatcher::class.java.name)

    /**
     * Delivers one batch of due messages.
     *
     * @return how many messages were handled, delivered or failed.
     */
    public fun dispatchDue(): Int {
        // Each delivery sets the event's own tenant, which a ScopedValue cannot do inside a binding of another tenant or a
        // caller. Refused here, before any message is read, so a round started from a request fails at once instead of
        // using up the attempts of every message it reads.
        check(TenantContext.currentTenantId == null && TenantContext.currentCaller == null) {
            "The outbox dispatcher runs as system work, outside any tenant or caller scope; start its rounds from a scheduler thread."
        }
        val due = store.due(options.batchSize, clock.instant())
        due.forEach(::deliver)
        return due.size
    }

    /**
     * Deletes delivered messages older than [OutboxOptions.retainDelivered], batch by batch until a batch deletes fewer
     * than its size. Does nothing when retention is zero or less.
     *
     * @return how many messages were deleted.
     */
    public fun pruneDelivered(): Int {
        // Like a round: system work, never started from a request's scope.
        check(TenantContext.currentTenantId == null && TenantContext.currentCaller == null) {
            "Pruning the outbox is system work, outside any tenant or caller scope; start it from a scheduler thread."
        }
        if (options.retainDelivered.isZero || options.retainDelivered.isNegative) return 0
        val before = clock.instant() - options.retainDelivered
        var total = 0
        do {
            val deleted = store.pruneDelivered(before, options.pruneBatchSize)
            total += deleted
        } while (deleted >= options.pruneBatchSize)
        return total
    }

    // Any failure, a message that does not read as an event included, counts as an attempt: a message that can never be
    // delivered ends dead after maxAttempts instead of blocking the outbox.
    @Suppress("TooGenericExceptionCaught")
    private fun deliver(message: OutboxMessage) {
        try {
            val envelope = EventEnvelope.fromJson(message.json)
            for (subscriber in subscribers.filter { envelope.type in it.eventTypes || EventSubscriber.ALL_TYPES in it.eventTypes }) {
                scope.run(envelope) { subscriber.handle(envelope) }
            }
            store.markDelivered(message.id, clock.instant())
        } catch (exception: Exception) {
            val attempts = message.attempts + 1
            val dead = attempts >= options.maxAttempts
            if (dead) {
                logger.log(
                    System.Logger.Level.ERROR,
                    "Event ${message.id} (${message.type}) could not be delivered after $attempts attempts; " +
                        "kept as dead for an operator",
                    exception,
                )
            } else {
                logger.log(
                    System.Logger.Level.WARNING,
                    "Delivery of event ${message.id} (${message.type}) failed on attempt $attempts",
                    exception,
                )
            }
            store.markFailed(message.id, attempts, describe(exception), clock.instant() + backoff(attempts), dead)
            // Restored only after the store update, which a blocking store could not make on an interrupted thread.
            if (exception is InterruptedException) Thread.currentThread().interrupt()
        }
    }

    // Doubles the base delay with every failure, capped at maxRetryDelay; the exponent is capped so it cannot overflow.
    internal fun backoff(attempts: Int): Duration {
        val exponent = (attempts - 1).coerceIn(0, MAX_DOUBLINGS)
        val factor = 1L shl exponent
        // Compared before multiplying, so a long base delay cannot overflow Duration.
        return if (options.baseRetryDelay > options.maxRetryDelay.dividedBy(factor)) {
            options.maxRetryDelay
        } else {
            options.baseRetryDelay.multipliedBy(factor)
        }
    }

    private fun describe(exception: Exception): String = "${exception.javaClass.simpleName}: ${exception.message}"

    private companion object {
        const val MAX_DOUBLINGS = 30
    }
}
