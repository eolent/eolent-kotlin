package com.eolentislabs.eolent.webhooks.api

import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.openapi.ApiRequired
import com.eolentislabs.eolent.web.security.EolentOperation
import com.eolentislabs.eolent.webhooks.application.Delivery
import com.eolentislabs.eolent.webhooks.application.DeliveryPosition
import com.eolentislabs.eolent.webhooks.application.DeliveryStatus
import com.eolentislabs.eolent.webhooks.application.Subscription
import com.eolentislabs.eolent.webhooks.application.SubscriptionChange
import com.eolentislabs.eolent.webhooks.application.SubscriptionWithSecret
import com.eolentislabs.eolent.webhooks.application.WebhookService
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/** A subscription as a read shows it: never with its signing secret. */
public data class WebhookSubscriptionResponse(
    val id: UUID,
    val url: String,
    val eventTypes: List<String>,
    val active: Boolean,
    val secretSetAt: Instant,
    val createdAt: Instant,
    val version: String,
)

/** The answer of creation and rotation: the subscription and its signing secret, the only time the secret is returned. */
public data class WebhookSubscriptionWithSecretResponse(
    val id: UUID,
    val url: String,
    val eventTypes: List<String>,
    val active: Boolean,
    val secretSetAt: Instant,
    val createdAt: Instant,
    val version: String,
    @field:Schema(description = "The signing secret, whsec_<base64>: in the answer of creation and rotation only, never again.")
    val secret: String,
)

public data class WebhookSubscriptionListResponse(
    val items: List<WebhookSubscriptionResponse>,
    val nextCursor: String?,
)

/** A page of deliveries (the list has no total). */
public data class WebhookDeliveryListResponse(
    val items: List<WebhookDeliveryResponse>,
    val nextCursor: String?,
)

/** The body of creation. */
public data class CreateWebhookSubscriptionBody(
    @ApiRequired val url: String?,
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @ApiRequired val eventTypes: List<String>?,
)

/** The body of a change (JSON Merge Patch), for the API document: [change] reads the patch itself. */
public data class UpdateWebhookSubscriptionBody(
    val url: String? = null,
    val eventTypes: List<String>? = null,
    val active: Boolean? = null,
)

/** A delivery. */
public data class WebhookDeliveryResponse(
    val id: UUID,
    val subscriptionId: UUID,
    val eventId: UUID,
    val eventType: String,
    /** `pending`, `delivering` (an attempt in flight), `succeeded` or `failed`, as eolent-dotnet names them. */
    val status: String,
    val attempts: Int,
    val createdAt: Instant,
    val lastAttemptAt: Instant? = null,
    val nextAttemptAt: Instant? = null,
    val lastStatus: Int? = null,
    val lastError: String? = null,
)

/** The operations of the webhooks module (hub `spec/events.md` section 9, the example manifest `webhooks.module.json`). */
@RestController
@Suppress("TooManyFunctions") // One handler per operation of the manifest.
public class WebhooksController(
    private val service: WebhookService,
    private val cursors: ListCursors,
) {
    @GetMapping("/api/v1/webhook-subscriptions")
    @EolentOperation("webhooksSubscriptionsList")
    public fun list(): WebhookSubscriptionListResponse = WebhookSubscriptionListResponse(service.list(false).map { show(it) }, null)

    @PostMapping("/api/v1/webhook-subscriptions")
    @EolentOperation("webhooksSubscriptionsCreate")
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateWebhookSubscriptionBody,
        response: HttpServletResponse,
    ): WebhookSubscriptionWithSecretResponse = created(service.create(body.url, body.eventTypes, false), response, "webhook-subscriptions")

    @GetMapping("/api/v1/webhook-subscriptions/{webhookSubscriptionId}")
    @EolentOperation("webhooksSubscriptionsGet")
    public fun get(
        @PathVariable webhookSubscriptionId: String,
        response: HttpServletResponse,
    ): WebhookSubscriptionResponse = tagged(service.get(id(webhookSubscriptionId), false), response)

    @PatchMapping("/api/v1/webhook-subscriptions/{webhookSubscriptionId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("webhooksSubscriptionsUpdate", ifMatch = true)
    public fun update(
        @PathVariable webhookSubscriptionId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = UpdateWebhookSubscriptionBody::class))])
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): WebhookSubscriptionResponse {
        val change = change(patch)
        val updated = service.update(id(webhookSubscriptionId), false, change) { Versions.requireIfMatch(request, it.version.toString()) }
        return tagged(updated, response)
    }

    @DeleteMapping("/api/v1/webhook-subscriptions/{webhookSubscriptionId}")
    @EolentOperation("webhooksSubscriptionsDelete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun delete(
        @PathVariable webhookSubscriptionId: String,
    ) {
        service.delete(id(webhookSubscriptionId), false)
    }

    @PostMapping("/api/v1/webhook-subscriptions/{webhookSubscriptionId}/actions/rotate-secret")
    @EolentOperation("webhooksSubscriptionsRotateSecret")
    public fun rotate(
        @PathVariable webhookSubscriptionId: String,
    ): WebhookSubscriptionWithSecretResponse = withSecret(service.rotate(id(webhookSubscriptionId), false))

    @GetMapping("/api/v1/webhook-deliveries")
    @EolentOperation("webhooksDeliveriesList")
    @EolentList(
        filters = [ListFilter("subscriptionId", ListFilterType.UUID), ListFilter("status")],
        sortable = ["createdAt"],
        defaultSort = "-createdAt",
    )
    public fun deliveries(request: ListRequest): WebhookDeliveryListResponse = deliveries(request, false)

    @PostMapping("/api/v1/webhook-deliveries/{webhookDeliveryId}/actions/resend")
    @EolentOperation("webhooksDeliveriesResend")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public fun resend(
        @PathVariable webhookDeliveryId: String,
    ): WebhookDeliveryResponse = show(service.resend(id(webhookDeliveryId), false))

    @GetMapping("/api/v1/host-webhook-subscriptions")
    @EolentOperation("webhooksHostSubscriptionsList")
    public fun hostList(): WebhookSubscriptionListResponse = WebhookSubscriptionListResponse(service.list(true).map { show(it) }, null)

    @PostMapping("/api/v1/host-webhook-subscriptions")
    @EolentOperation("webhooksHostSubscriptionsCreate")
    @ResponseStatus(HttpStatus.CREATED)
    public fun hostCreate(
        @RequestBody body: CreateWebhookSubscriptionBody,
        response: HttpServletResponse,
    ): WebhookSubscriptionWithSecretResponse =
        created(service.create(body.url, body.eventTypes, true), response, "host-webhook-subscriptions")

    @DeleteMapping("/api/v1/host-webhook-subscriptions/{hostWebhookSubscriptionId}")
    @EolentOperation("webhooksHostSubscriptionsDelete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun hostDelete(
        @PathVariable hostWebhookSubscriptionId: String,
    ) {
        service.delete(id(hostWebhookSubscriptionId), true)
    }

    @PostMapping("/api/v1/host-webhook-subscriptions/{hostWebhookSubscriptionId}/actions/rotate-secret")
    @EolentOperation("webhooksHostSubscriptionsRotateSecret")
    public fun hostRotate(
        @PathVariable hostWebhookSubscriptionId: String,
    ): WebhookSubscriptionWithSecretResponse = withSecret(service.rotate(id(hostWebhookSubscriptionId), true))

    @GetMapping("/api/v1/host-webhook-deliveries")
    @EolentOperation("webhooksHostDeliveriesList")
    @EolentList(
        filters = [ListFilter("subscriptionId", ListFilterType.UUID), ListFilter("status")],
        sortable = ["createdAt"],
        defaultSort = "-createdAt",
    )
    public fun hostDeliveries(request: ListRequest): WebhookDeliveryListResponse = deliveries(request, true)

    @PostMapping("/api/v1/host-webhook-deliveries/{hostWebhookDeliveryId}/actions/resend")
    @EolentOperation("webhooksHostDeliveriesResend")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public fun hostResend(
        @PathVariable hostWebhookDeliveryId: String,
    ): WebhookDeliveryResponse = show(service.resend(id(hostWebhookDeliveryId), true))

    private fun deliveries(
        request: ListRequest,
        host: Boolean,
    ): WebhookDeliveryListResponse {
        val sort = request.sort.singleOrNull()
        if (sort == null || sort.property != "createdAt" || !sort.descending) fail("sort")
        val subscriptions =
            request.equal["subscriptionId"]
                .orEmpty()
                .map { it as? UUID ?: UUID.fromString(it.toString()) }
                .toSet()
        val statuses =
            request.equal["status"]
                .orEmpty()
                .map {
                    DeliveryStatus.fromWireName(it.toString()) ?: fail("filter[status]")
                }.toSet()
        val after =
            request.after.takeIf { it.isNotEmpty() }?.let { values ->
                runCatching { DeliveryPosition(Instant.parse(values[0]), UUID.fromString(values[1])) }.getOrNull()
                    ?: fail("cursor")
            }
        val page = service.deliveries(host, subscriptions, statuses, request.limit, after)
        val shown = cursors.page(page.items.map(::show), request, page.hasMore, { listOf(it.createdAt.toString(), it.id.toString()) })
        return WebhookDeliveryListResponse(shown.items, shown.nextCursor)
    }

    private fun created(
        made: SubscriptionWithSecret,
        response: HttpServletResponse,
        collection: String,
    ): WebhookSubscriptionWithSecretResponse {
        response.setHeader("Location", "/api/v1/$collection/${made.subscription.id}")
        Versions.setETag(response, made.subscription.version.toString())
        return withSecret(made)
    }

    private fun tagged(
        subscription: Subscription,
        response: HttpServletResponse,
    ): WebhookSubscriptionResponse {
        Versions.setETag(response, subscription.version.toString())
        return show(subscription)
    }
}

private fun withSecret(made: SubscriptionWithSecret) =
    WebhookSubscriptionWithSecretResponse(
        made.subscription.id,
        made.subscription.url,
        made.subscription.eventTypes,
        made.subscription.active,
        made.subscription.secretSetAt,
        made.subscription.createdAt,
        made.subscription.version.toString(),
        made.secret,
    )

private fun show(subscription: Subscription) =
    WebhookSubscriptionResponse(
        subscription.id,
        subscription.url,
        subscription.eventTypes,
        subscription.active,
        subscription.secretSetAt,
        subscription.createdAt,
        subscription.version.toString(),
    )

private fun show(delivery: Delivery) =
    WebhookDeliveryResponse(
        delivery.id,
        delivery.subscriptionId,
        delivery.eventId,
        delivery.eventType,
        delivery.status.wireName,
        delivery.attempts,
        delivery.createdAt,
        delivery.lastAttemptAt,
        delivery.nextAttemptAt,
        delivery.lastStatus,
        delivery.lastError,
    )

// JSON Merge Patch: an absent property is left alone; a value of the wrong type is invalid.
private fun change(patch: Map<String, Any?>): SubscriptionChange {
    val url = if ("url" in patch) patch["url"] as? String ?: failAt("/url") else null
    val types =
        if ("eventTypes" in patch) {
            (patch["eventTypes"] as? List<*>)?.mapIndexed { i, type -> type as? String ?: failAt("/eventTypes/$i") }
                ?: failAt("/eventTypes")
        } else {
            null
        }
    val active = if ("active" in patch) patch["active"] as? Boolean ?: failAt("/active") else null
    return SubscriptionChange(url, types, active)
}

// An id that is not a UUID names nothing: the same 404.
private fun id(text: String): UUID =
    try {
        UUID.fromString(text).takeIf { it.toString() == text.lowercase() } ?: throw NotFoundException()
    } catch (_: IllegalArgumentException) {
        throw NotFoundException()
    }

private fun invalid(name: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(name))

private fun invalidPointer(pointer: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(pointer))

private fun fail(name: String): Nothing = throw invalid(name)

private fun failAt(pointer: String): Nothing = throw invalidPointer(pointer)
