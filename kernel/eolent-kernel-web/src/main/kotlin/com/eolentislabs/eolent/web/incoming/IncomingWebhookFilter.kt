package com.eolentislabs.eolent.web.incoming

import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.events.SystemComponent
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyConflictException
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyRecord
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyResponse
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.Problem
import com.eolentislabs.eolent.web.ProblemWriter
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.util.UUID

/**
 * Serves the [IncomingWebhookEndpoint]s, outside the user API's authentication, in the order of hub `spec/events.md`
 * section 10: the body limit while it is read, the tenant from the endpoint, the signature on the raw bytes, the claim of
 * the sender's event id in the idempotency store, and the handler in a unit of work with the `system` actor. Every
 * refusal changes nothing; every verification failure, and an unknown registration, is the same `401`.
 */
public class IncomingWebhookFilter(
    endpoints: List<IncomingWebhookEndpoint>,
    private val settings: () -> Settings?,
    private val store: () -> IdempotencyStore?,
    private val unitOfWork: () -> UnitOfWork?,
    private val writer: ProblemWriter,
    private val clock: Clock = Clock.systemUTC(),
) : OncePerRequestFilter() {
    private val endpoints: List<IncomingWebhookEndpoint> = endpoints.toList()
    private val log = System.getLogger(IncomingWebhookFilter::class.java.name)
    private val json = JsonMapper.builder().build()

    init {
        endpoints.groupBy { it.name }.filterValues { it.size > 1 }.keys.firstOrNull()?.let {
            error(
                "Two incoming webhooks are named \"$it\".",
            )
        }
    }

    override fun shouldNotFilter(request: HttpServletRequest): Boolean = endpoints.none { it.pattern.matches(request.requestURI) }

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val (endpoint, match) = endpoints.firstNotNullOf { e -> e.pattern.matchEntire(request.requestURI)?.let { e to it } }
        if (request.method != "POST") {
            return writer.write(request, response, Problem(PlatformErrors.METHOD_NOT_ALLOWED, headers = mapOf("Allow" to "POST")))
        }
        // 1. The body limit, before anything is buffered for the verification.
        val body = body(request, endpoint.maxBodyBytes) ?: return tooLarge(request, response)
        // 2. The tenant from the endpoint's configuration.
        val tenantId = tenantOf(endpoint, match) ?: return unauthorized(request, response, endpoint, "an unknown registration")
        // 3. The signature, with the secret setting of that tenant.
        val headers = request.headerNames.toList().associate { it.lowercase() to request.getHeader(it) }
        if (!verified(endpoint, tenantId, headers, body)) return unauthorized(request, response, endpoint, "a failed verification")
        // 4. The sender's event id, read only now, claimed per endpoint and tenant.
        val eventId = eventId(endpoint, headers, body) ?: return writer.write(request, response, Problem(PlatformErrors.BAD_REQUEST))
        val claims = checkNotNull(store()) { "The incoming webhook ${endpoint.name} needs the idempotency store (eolent-kernel-data)." }
        val subject = "incoming-webhook:${endpoint.name}@$tenantId"
        claims.find(subject, eventId)?.let { return repeated(request, response, endpoint, eventId, it) }
        // 5. The handler, as the system naming the sender, in one unit of work with the claim.
        val answer =
            try {
                handle(endpoint, claims, subject, tenantId, eventId, headers, body)
            } catch (_: IdempotencyConflictException) {
                // Another request with the same event id committed first: answered from it.
                return claims.find(subject, eventId)?.let { repeated(request, response, endpoint, eventId, it) }
                    ?: writer.write(request, response, Problem(PlatformErrors.forStatus(CONFLICT)))
            } catch (failure: EolentException) {
                // A handler's refusal of the message (a validation error): its problem, nothing changed, the claim released.
                return writer.write(request, response, Problem.of(failure))
            }
        write(response, answer.status, answer.json)
    }

    // Null when the body is over the limit: declared, or found while it is read.
    private fun body(
        request: HttpServletRequest,
        limit: Int,
    ): ByteArray? {
        if (request.contentLengthLong > limit) return null
        return request.inputStream.readNBytes(limit + 1).takeIf { it.size <= limit }
    }

    private fun tenantOf(
        endpoint: IncomingWebhookEndpoint,
        match: MatchResult,
    ): UUID? =
        when (val tenant = endpoint.tenant) {
            is IncomingTenant.Bound -> tenant.tenantId
            is IncomingTenant.ByRegistration -> match.groups[tenant.pathVariable]?.value?.let(tenant.registrations)
        }

    // No secret set for the tenant is a failed verification, like a wrong signature. Any other failure (the database, a
    // setting that is not a secret) is thrown, so the sender gets a 5xx and retries.
    private fun verified(
        endpoint: IncomingWebhookEndpoint,
        tenantId: UUID,
        headers: Map<String, String>,
        body: ByteArray,
    ): Boolean {
        val secret = TenantContext.inTenant(tenantId) { settings()?.secret(endpoint.secretSetting) } ?: return false
        return Signatures.verify(endpoint.verification, secret, headers, body, clock.instant(), endpoint.tolerance)
    }

    @Suppress("LongParameterList") // What one notification is: the endpoint, its claim, its tenant and the request.
    private fun handle(
        endpoint: IncomingWebhookEndpoint,
        claims: IdempotencyStore,
        subject: String,
        tenantId: UUID,
        eventId: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): IncomingWebhookResponse {
        val work = checkNotNull(unitOfWork()) { "The incoming webhook ${endpoint.name} needs the unit of work (eolent-kernel-data)." }
        val notification = IncomingWebhook(endpoint.name, tenantId, eventId, body, headers)
        claims.claim(subject, eventId, HASH, endpoint.retainEventIds)
        val answer =
            try {
                TenantContext.inTenant(tenantId) {
                    SystemComponent.run(SystemComponent("incoming-webhook:${endpoint.name}")) {
                        work.run { outbox -> endpoint.handler(notification, outbox) }
                    }
                }
            } catch (failure: IdempotencyConflictException) {
                throw failure
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                // A failed handler releases the claim, so the sender's retry runs again; the failure is a 500.
                claims.release(subject, eventId)
                throw failure
            }
        if (!claims.complete(
                subject,
                eventId,
                IdempotencyResponse(
                    answer.status,
                    CONTENT_TYPE.takeIf { answer.json != null },
                    null,
                    null,
                    answer.json?.toByteArray() ?: ByteArray(0),
                ),
            )
        ) {
            log.log(System.Logger.Level.WARNING, "The incoming webhook ${endpoint.name} did not commit its claim; a repeat runs again")
        }
        return answer
    }

    // A repeat of a claimed event id: the kept answer, also with another body (logged), or 409 while the first still runs.
    private fun repeated(
        request: HttpServletRequest,
        response: HttpServletResponse,
        endpoint: IncomingWebhookEndpoint,
        eventId: String,
        record: IdempotencyRecord,
    ) {
        val kept = record.response ?: return writer.write(request, response, Problem(PlatformErrors.forStatus(CONFLICT)))
        log.log(System.Logger.Level.INFO, "The incoming webhook ${endpoint.name} received event $eventId again; answered as the first time")
        write(response, kept.status, kept.body.takeIf { it.isNotEmpty() }?.toString(Charsets.UTF_8))
    }

    private fun eventId(
        endpoint: IncomingWebhookEndpoint,
        headers: Map<String, String>,
        body: ByteArray,
    ): String? =
        when (val source = endpoint.eventId) {
            is IncomingEventId.Header -> {
                headers[source.name.lowercase()]
            }

            is IncomingEventId.JsonField -> {
                runCatching {
                    json
                        .readTree(body)
                        .at(source.pointer)
                        .takeIf { it.isString || it.isNumber }
                        ?.asString()
                }.getOrNull()
            }
        }?.takeIf { it.isNotBlank() && it.length <= MAX_EVENT_ID }

    private fun unauthorized(
        request: HttpServletRequest,
        response: HttpServletResponse,
        endpoint: IncomingWebhookEndpoint,
        why: String,
    ) {
        log.log(System.Logger.Level.INFO, "The incoming webhook ${endpoint.name} refused a request: $why")
        writer.write(request, response, Problem(PlatformErrors.UNAUTHENTICATED))
    }

    private fun tooLarge(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = writer.write(request, response, Problem(PlatformErrors.PAYLOAD_TOO_LARGE))

    private fun write(
        response: HttpServletResponse,
        status: Int,
        body: String?,
    ) {
        response.status = status
        response.setHeader("Cache-Control", "no-store")
        if (body != null) {
            response.contentType = CONTENT_TYPE
            response.outputStream.write(body.toByteArray())
        }
    }

    private companion object {
        const val CONFLICT = 409
        const val CONTENT_TYPE = "application/json"
        const val HASH = "incoming"
        const val MAX_EVENT_ID = 255
    }
}
