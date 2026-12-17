package com.eolentislabs.eolent.webhooks.infrastructure

import com.eolentislabs.eolent.http.EolentHttpClients
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.secrets.RecordSecrets
import com.eolentislabs.eolent.kernel.secrets.SecretUnreadableException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.webhooks.application.Delivery
import com.eolentislabs.eolent.webhooks.application.DeliveryStatus
import com.eolentislabs.eolent.webhooks.application.Subscription
import com.eolentislabs.eolent.webhooks.application.WebhookOptions
import com.eolentislabs.eolent.webhooks.application.WebhookSecrets
import com.eolentislabs.eolent.webhooks.application.WebhookSignatures
import com.eolentislabs.eolent.webhooks.application.WebhookStore
import org.springframework.context.SmartLifecycle
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Semaphore

/**
 * The webhooks module's subscriber of every event (hub ADR 0021 decision 1): in the event's tenant it adds a delivery for
 * each active matching subscription (tenant subscriptions for an event with that `tenantid`, host subscriptions for an
 * event without one), and makes no request, so the outbox never waits for a receiver. A redelivery adds nothing.
 */
public class WebhookSubscriber(
    private val store: WebhookStore,
    private val clock: Clock = Clock.systemUTC(),
) : EventSubscriber {
    override val eventTypes: Set<String> = setOf(EventSubscriber.ALL_TYPES)

    override fun handle(envelope: EventEnvelope) {
        val key = Subscription.tenantKey(envelope.context.tenantId)
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val body = envelope.toJson()
        for (subscription in store.active(key).filter { it.matches(envelope.type) }) {
            store.insertDelivery(
                Delivery(
                    id = UUID.randomUUID(),
                    subscriptionId = subscription.id,
                    tenantId = envelope.context.tenantId,
                    eventId = envelope.id,
                    eventType = envelope.type,
                    eventJson = body,
                    status = DeliveryStatus.PENDING,
                    attempts = 0,
                    createdAt = now,
                    nextAttemptAt = now,
                ),
            )
        }
    }
}

/**
 * Delivers due deliveries (hub `spec/events.md` section 9): at most one in flight per subscription and
 * [WebhookOptions.maxInFlight] on the instance, each on its own virtual thread, so a slow receiver holds up only its own
 * subscription. A request is a signed `POST` of the event in the structured mode through a checked client (no internal
 * address, no redirect); a `2xx` within the timeout is a success. A failure is retried with doubling waits until the
 * retry period after the delivery's first attempt has passed; a subscription whose attempts all failed for the pause
 * period is set inactive, and its paused event is published with that change.
 */
@Suppress("LongParameterList")
public class WebhookDispatcher(
    private val store: WebhookStore,
    private val secrets: RecordSecrets,
    clients: EolentHttpClients,
    private val unitOfWork: UnitOfWork,
    private val clock: Clock = Clock.systemUTC(),
    private val options: WebhookOptions = WebhookOptions(),
) {
    private val logger = System.getLogger(WebhookDispatcher::class.java.name)
    private val slots = Semaphore(options.maxInFlight)
    private val client: RestClient =
        clients.client("webhooks") {
            checkAddresses = true
            circuitBreaker = false
            maxAttempts = 1
            attemptTimeout = options.requestTimeout
            totalTimeout = options.requestTimeout
        }

    /** One round: attempts of stopped instances are released, and due deliveries are started. Returns how many started. */
    public fun round(): Int {
        val now = clock.instant()
        store.release(now - options.requestTimeout.multipliedBy(STALE_FACTOR))
        val free = slots.availablePermits()
        if (free <= 0) return 0
        var started = 0
        // Due deliveries of different subscriptions (the store gives one per subscription), while a slot is free; one
        // another instance took is let go.
        for (delivery in store.due(now, free).distinctBy { it.subscriptionId }) {
            if (!slots.tryAcquire()) break
            if (store.take(delivery, now)) {
                started++
                Thread.ofVirtual().start {
                    try {
                        attempt(delivery, now)
                    } finally {
                        slots.release()
                    }
                }
            } else {
                slots.release()
            }
        }
        return started
    }

    // Every failure of an attempt ends it as a failed attempt; nothing escapes into the thread.
    @Suppress("TooGenericExceptionCaught")
    private fun attempt(
        delivery: Delivery,
        startedAt: Instant,
    ) {
        val subscription = store.subscriptionById(delivery.subscriptionId) ?: return
        val firstAttempt = delivery.firstAttemptAt ?: startedAt
        val (status, error) = outcome(subscription, delivery)
        val delivered = status != null && status in SUCCESS
        val now = clock.instant()
        // The last retry is at the end of the retry period itself, so a receiver that is down keeps getting attempts until
        // its subscription can be paused (the two periods are equal by default).
        val end = firstAttempt + options.retryPeriod
        val proposed = now.plus(options.retryDelay(delivery.attempts + 1))
        val next =
            when {
                delivered -> null
                proposed <= end -> proposed
                now < end -> end
                else -> null
            }
        try {
            // An attempt released meanwhile (this instance looked stopped) is not recorded, and counts for nothing.
            if (store.finish(delivery, startedAt, delivered, status, error ?: status?.let { "answered $it" }, next, now)) {
                if (delivered) store.setFailing(subscription.id, null) else failed(subscription, startedAt, now)
            }
        } catch (exception: RuntimeException) {
            logger.log(System.Logger.Level.ERROR, "The end of delivery ${delivery.id} could not be recorded", exception)
        }
    }

    // The receiver's status, or why there is none.
    @Suppress("TooGenericExceptionCaught")
    private fun outcome(
        subscription: Subscription,
        delivery: Delivery,
    ): Pair<Int?, String?> =
        try {
            send(subscription, delivery) to null
        } catch (failure: OutgoingCallFailure) {
            // Every failure of the kernel's client is one of its kinds (the library's exception is inside it); the
            // receiver's answer, whatever its status, is returned by send.
            null to failure.kind.name + ": " + failure.message
        } catch (exception: Exception) {
            null to exception.javaClass.simpleName + ": " + exception.message
        }

    private fun send(
        subscription: Subscription,
        delivery: Delivery,
    ): Int {
        val body = delivery.eventJson.toByteArray(Charsets.UTF_8)
        val timestamp = clock.instant().epochSecond
        // Without the current secret the attempt fails: the receiver was given it, so the previous one alone would be
        // refused, and nothing would say why. Never an unsigned request.
        val current =
            secrets.reveal(WebhookSecrets.CURRENT, subscription.id, subscription.secretProtected)
                ?: throw SecretUnreadableException("The signing secret of the subscription cannot be decrypted.")
        val keys =
            listOfNotNull(
                current,
                subscription.previousSecretProtected
                    ?.takeIf { subscription.previousSecretUntil?.isAfter(clock.instant()) == true }
                    ?.let { secrets.reveal(WebhookSecrets.PREVIOUS, subscription.id, it) },
            )
        return client
            .post()
            .uri(java.net.URI(subscription.url))
            .contentType(CLOUD_EVENTS)
            .header("webhook-id", delivery.eventId.toString())
            .header("webhook-timestamp", timestamp.toString())
            .header("webhook-signature", WebhookSignatures.signature(delivery.eventId.toString(), timestamp, body, keys))
            .body(body)
            .retrieve()
            .onStatus({ true }) { _, _ -> }
            .toBodilessEntity()
            .statusCode
            .value()
    }

    // The first failure after the last success starts the pause period; at its end the subscription is set inactive.
    private fun failed(
        subscription: Subscription,
        attemptStarted: Instant,
        now: Instant,
    ) {
        // Counted from the start of the failed attempt, like the delivery's retry period.
        store.setFailing(subscription.id, attemptStarted.truncatedTo(ChronoUnit.MICROS))
        val since = store.subscriptionById(subscription.id)?.failingSince ?: return
        if (Duration.between(since, now) < options.pausePeriod) return
        val type = if (subscription.tenantId == null) "webhooks.host-subscription.paused" else "webhooks.subscription.paused"
        val pause = {
            unitOfWork.run { outbox ->
                if (store.pause(subscription.id, now)) {
                    outbox.publish(
                        type,
                        mapOf("subscriptionId" to subscription.id.toString(), "url" to subscription.url),
                        subscription.id.toString(),
                    )
                    logger.log(
                        System.Logger.Level.WARNING,
                        "Webhook subscription ${subscription.id} was set inactive after failing since $since",
                    )
                }
            }
        }
        if (subscription.tenantId != null) TenantContext.inTenant(subscription.tenantId!!, pause) else TenantContext.run(null, null, pause)
    }

    private companion object {
        val SUCCESS = 200..299
        val CLOUD_EVENTS: MediaType = MediaType.parseMediaType("application/cloudevents+json")

        // A delivery still "delivering" after this many request timeouts belongs to an instance that stopped.
        const val STALE_FACTOR = 4L
    }
}

/** Runs [WebhookDispatcher] rounds on a virtual thread, every [interval]. */
public class WebhookDispatcherLifecycle(
    private val round: () -> Unit,
    private val interval: Duration = Duration.ofMillis(DEFAULT_INTERVAL_MILLIS),
) : SmartLifecycle {
    public constructor(
        dispatcher: WebhookDispatcher,
        interval: Duration = Duration.ofMillis(DEFAULT_INTERVAL_MILLIS),
    ) : this({ dispatcher.round() }, interval)

    private val logger = System.getLogger(WebhookDispatcherLifecycle::class.java.name)

    @Volatile private var thread: Thread? = null

    // Set before the thread starts: the loop must not read a thread that start() has not yet stored.
    @Volatile private var running = false

    override fun start() {
        if (running) return
        running = true
        thread =
            Thread.ofVirtual().name("eolent-webhook-deliveries").start {
                while (running) {
                    try {
                        round()
                    } catch (
                        @Suppress("TooGenericExceptionCaught") exception: RuntimeException,
                    ) {
                        logger.log(System.Logger.Level.ERROR, "A webhook delivery round failed", exception)
                    }
                    try {
                        Thread.sleep(interval)
                    } catch (_: InterruptedException) {
                        return@start
                    }
                }
            }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = Int.MAX_VALUE - PHASE_OFFSET

    private companion object {
        const val DEFAULT_INTERVAL_MILLIS = 500L
        const val PHASE_OFFSET = 2048
    }
}
