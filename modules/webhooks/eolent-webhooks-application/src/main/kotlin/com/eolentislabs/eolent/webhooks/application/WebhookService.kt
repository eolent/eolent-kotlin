package com.eolentislabs.eolent.webhooks.application

import com.eolentislabs.eolent.kernel.audit.AuditChange
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.secrets.RecordSecrets
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Checks a target address a request sets: `400 Eolent.Validation` at the pointer when it is not allowed. */
public fun interface TargetCheck {
    public fun check(
        url: String?,
        pointer: String,
    )
}

/** A subscription with the plain signing secret: the answer of creation and rotation only. */
public data class SubscriptionWithSecret(
    val subscription: Subscription,
    val secret: String,
)

/** The changes of a merge patch: null leaves a property as it is. */
public data class SubscriptionChange(
    val url: String? = null,
    val eventTypes: List<String>? = null,
    val active: Boolean? = null,
)

/**
 * The operations on subscriptions and deliveries. [host] chooses the host subscriptions (events without a tenant) or the
 * current tenant's. The signing secret is generated here, returned by creation and rotation only, and stored protected
 * with the key ring (hub ADR 0021 decision 4).
 */
@Suppress("TooManyFunctions", "LongParameterList") // One method per operation of the manifest.
public class WebhookService(
    private val store: WebhookStore,
    private val secrets: RecordSecrets,
    private val targets: TargetCheck,
    private val unitOfWork: UnitOfWork,
    private val audit: AuditTrail?,
    private val clock: Clock,
    private val options: WebhookOptions = WebhookOptions(),
) {
    public fun list(host: Boolean): List<Subscription> = store.subscriptions(key(host))

    public fun get(
        id: UUID,
        host: Boolean,
    ): Subscription = store.subscription(id, key(host)) ?: throw NotFoundException()

    public fun create(
        url: String?,
        eventTypes: List<String>?,
        host: Boolean,
    ): SubscriptionWithSecret {
        validate(url, eventTypes, required = true)
        val now = now()
        val secret = WebhookSignatures.newSecret()
        val id = UUID.randomUUID()
        val subscription =
            Subscription(
                id = id,
                tenantId = tenant(host),
                url = checkNotNull(url),
                eventTypes = checkNotNull(eventTypes),
                active = true,
                secretProtected = secrets.protect(WebhookSecrets.CURRENT, id, secret),
                secretSetAt = now,
                previousSecretProtected = null,
                previousSecretUntil = null,
                failingSince = null,
                createdAt = now,
                updatedAt = now,
                version = 1,
            )
        unitOfWork.run { outbox ->
            store.insert(subscription)
            record(
                outbox,
                host,
                AuditKind.CREATE,
                subscription.id,
                AuditChanges.between(null, shown(subscription)) + AuditChange.secret("/secret"),
            )
        }
        return SubscriptionWithSecret(subscription, secret)
    }

    /** A merge patch; [ifMatch] checks the version first (`412` on a stale one). */
    public fun update(
        id: UUID,
        host: Boolean,
        change: SubscriptionChange,
        ifMatch: (Subscription) -> Unit,
    ): Subscription {
        val current = get(id, host)
        ifMatch(current)
        validate(change.url, change.eventTypes, required = false)
        val reactivated = change.active == true && !current.active
        val updated =
            current.copy(
                url = change.url ?: current.url,
                eventTypes = change.eventTypes ?: current.eventTypes,
                active = change.active ?: current.active,
                // Reactivating starts the failing period afresh (spec/events.md section 9).
                failingSince = if (reactivated) null else current.failingSince,
                updatedAt = now(),
                version = current.version + 1,
            )
        unitOfWork.run { outbox ->
            if (!store.update(updated, current.version)) throw ConcurrencyConflictException()
            record(outbox, host, AuditKind.UPDATE, id, AuditChanges.between(shown(current), shown(updated)))
        }
        return updated
    }

    public fun delete(
        id: UUID,
        host: Boolean,
    ) {
        val current = get(id, host)
        unitOfWork.run { outbox ->
            if (!store.delete(id, key(host))) throw NotFoundException()
            record(outbox, host, AuditKind.DELETE, id, AuditChanges.between(shown(current), null).ifEmpty { emptyList() })
        }
    }

    /** A new secret; the previous one stays valid for the overlap, and requests then carry both signatures. */
    public fun rotate(
        id: UUID,
        host: Boolean,
    ): SubscriptionWithSecret {
        val current = get(id, host)
        val now = now()
        val secret = WebhookSignatures.newSecret()
        // Each column has its own purpose, so the old secret is protected again for the previous one. A secret that
        // cannot be read cannot stay valid.
        val previous = secrets.reveal(WebhookSecrets.CURRENT, id, current.secretProtected)
        val rotated =
            current.copy(
                secretProtected = secrets.protect(WebhookSecrets.CURRENT, id, secret),
                secretSetAt = now,
                previousSecretProtected = previous?.let { secrets.protect(WebhookSecrets.PREVIOUS, id, it) },
                previousSecretUntil = previous?.let { now + options.rotationOverlap },
                updatedAt = now,
                version = current.version + 1,
            )
        unitOfWork.run { outbox ->
            if (!store.updateSecrets(rotated, current.version)) throw ConcurrencyConflictException()
            audit?.recordAction(outbox, MODULE, entity(host), id.toString(), "rotate-secret")
        }
        return SubscriptionWithSecret(rotated, secret)
    }

    public fun deliveries(
        host: Boolean,
        subscriptionIds: Set<UUID>,
        statuses: Set<DeliveryStatus>,
        limit: Int,
        after: DeliveryPosition?,
    ): DeliveryPage = store.deliveries(key(host), subscriptionIds, statuses, limit, after)

    /** Queues a delivery again with the same `webhook-id`. */
    public fun resend(
        id: UUID,
        host: Boolean,
    ): Delivery = store.resend(id, key(host), now()) ?: throw NotFoundException()

    private fun validate(
        url: String?,
        eventTypes: List<String>?,
        required: Boolean,
    ) {
        val problems = mutableListOf<ValidationItem>()
        if (url == null && required) problems += ValidationItem(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/url"))
        if (url != null) {
            try {
                targets.check(url, "/url")
            } catch (refused: ValidationException) {
                problems += refused.items
            }
        }
        when {
            eventTypes == null && required -> {
                problems +=
                    ValidationItem(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/eventTypes"))
            }

            eventTypes != null && (eventTypes.isEmpty() || eventTypes.any { !EVENT_TYPE.matches(it) }) -> {
                problems += ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/eventTypes"))
            }
        }
        if (problems.isNotEmpty()) throw ValidationException(problems)
    }

    private fun record(
        outbox: Outbox,
        host: Boolean,
        kind: AuditKind,
        id: UUID,
        changes: List<AuditChange>,
    ) {
        audit?.recordChange(outbox, MODULE, entity(host), kind, id.toString(), changes)
    }

    private fun shown(subscription: Subscription): ObjectNode =
        JsonNodeFactory.instance.objectNode().apply {
            put("url", subscription.url)
            putArray("eventTypes").apply { subscription.eventTypes.forEach { add(it) } }
            put("active", subscription.active)
        }

    private fun key(host: Boolean): UUID = Subscription.tenantKey(tenant(host))

    private fun tenant(host: Boolean): UUID? = if (host) null else TenantContext.requireTenantId()

    private fun entity(host: Boolean) = if (host) "HostWebhookSubscription" else "WebhookSubscription"

    // Microseconds: what both databases keep.
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    public companion object {
        public const val MODULE: String = "webhooks"

        // An event type (`billing.invoice.confirmed`) or a module prefix (`billing.*`).
        private val EVENT_TYPE = Regex("^[a-z][a-z0-9-]*(\\.[a-z][a-z0-9-]*)*(\\.\\*)?$")
    }
}
