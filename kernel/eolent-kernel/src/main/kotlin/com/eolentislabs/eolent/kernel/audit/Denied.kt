package com.eolentislabs.eolent.kernel.audit

import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Writes events to the outbox in a transaction of their own, apart from any unit of work: for audit entries that have
 * no change to commit with. Returns once they are saved, and throws when they could not be.
 */
public fun interface OutboxWriter {
    public fun write(envelopes: List<EventEnvelope>)
}

/**
 * The rate limit of denied entries (hub `spec/audit.md` section 1): at most [AuditOptions.deniedPerMinute] entries per
 * actor per minute, across all tenants; further attempts are counted. When the window has ended, the actor's next denied
 * attempt first gets one summary of the old window (the tenant, kind and operation of the last attempt that was not
 * recorded, and how many were not), then starts a new window. There is no timer: a count that no later attempt closes is
 * lost, which the specification allows. That includes an actor that makes no attempt for 15 minutes: its window is then
 * forgotten, count and all, so idle actors do not keep memory. Thread-safe.
 */
public class DeniedAuditLimiter(
    private val options: AuditOptions = AuditOptions(),
) {
    /** What to publish for an attempt: the [summary] of a window that ended, and whether the attempt gets its own entry. */
    public data class Decision(
        val record: Boolean,
        val summary: Suppressed?,
    )

    /** The attempts of a window that were counted and not recorded, with the details of the last one. */
    public data class Suppressed(
        val caller: Caller,
        val count: Int,
        val tenantId: UUID?,
        val kind: AuditKind,
        val operation: String?,
    )

    private class State(
        val windowStart: Instant,
        var recorded: Int = 0,
        var last: Suppressed? = null,
    )

    // Keyed by the kind of principal as well as its id, so principals of different kinds never share a window.
    private val states = HashMap<Pair<PrincipalKind, UUID>, State>()
    private var nextSweep = Instant.MIN

    /** Counts an attempt by [caller] at [now] and says what to publish. */
    @Synchronized
    public fun admit(
        caller: Caller,
        tenantId: UUID?,
        kind: AuditKind,
        operation: String?,
        now: Instant,
    ): Decision {
        sweep(now)
        var summary: Suppressed? = null
        val key = caller.kind to caller.id
        var state = states[key]
        if (state != null && now >= state.windowStart + WINDOW) {
            summary = state.last
            state = null
        }
        if (state == null) state = State(now).also { states[key] = it }
        if (state.recorded < options.deniedPerMinute) {
            state.recorded++
            return Decision(true, summary)
        }
        state.last = Suppressed(caller, (state.last?.count ?: 0) + 1, tenantId, kind, operation)
        return Decision(false, summary)
    }

    // A window nobody closed is forgotten after a while, so a burst by many actors does not keep memory for ever.
    private fun sweep(now: Instant) {
        if (now < nextSweep) return
        nextSweep = now + WINDOW
        states.entries.removeIf { (_, state) ->
            now >= state.windowStart + FORGET || (now >= state.windowStart + WINDOW && state.last == null)
        }
    }

    private companion object {
        val WINDOW: Duration = Duration.ofMinutes(1)
        val FORGET: Duration = Duration.ofMinutes(15)
    }
}

/** A request refused for want of a permission or an enabled feature. */
public data class DeniedAttempt(
    val caller: Caller,
    /** The resolved tenant; null for an operation that has none. */
    val tenantId: UUID?,
    /** The `operationId` of the endpoint, when it has one. */
    val operation: String?,
    /** The HTTP method, which gives the kind of the attempted operation. */
    val method: String,
    /** The request path, which tells a custom action (`/actions/`) from a create. */
    val path: String,
)

/**
 * Records denied attempts (hub `spec/audit.md` section 1). Best effort: [record] never throws, so recording never
 * changes the response, and a lost entry is logged. It writes through [OutboxWriter], so the caller runs it where a
 * blocking write does not delay the response.
 */
public class DeniedAuditRecorder(
    modules: ModuleSet,
    private val factory: AuditEntryFactory,
    private val limiter: DeniedAuditLimiter,
    private val writer: OutboxWriter,
    private val clock: Clock,
) {
    private val logger: System.Logger = System.getLogger(DeniedAuditRecorder::class.java.name)

    // The entity each operation names, as Module.Entity; null for an operation that names none.
    private val resourceTypes: Map<String, String?> =
        modules.manifests
            .flatMap { manifest -> manifest.operations.map { it.operationId to it.entity?.let { e -> "${manifest.pascalName}.$e" } } }
            .toMap()

    @Suppress("TooGenericExceptionCaught")
    public fun record(attempt: DeniedAttempt) {
        try {
            val kind = kindOf(attempt.method, attempt.path)
            val decision = limiter.admit(attempt.caller, attempt.tenantId, kind, attempt.operation, clock.instant())
            val resourceType = attempt.operation?.let { resourceTypes[it] }
            writeDecision(
                factory,
                writer,
                decision,
            ) { factory.createDenied(attempt.caller, attempt.tenantId, kind, attempt.operation, resourceType) }
        } catch (exception: Exception) {
            logger.log(
                System.Logger.Level.WARNING,
                "The audit entry of a denied attempt on ${attempt.operation ?: attempt.path} could not be recorded",
                exception,
            )
        }
    }

    private companion object {
        fun kindOf(
            method: String,
            path: String,
        ): AuditKind =
            when (method.uppercase()) {
                "GET", "HEAD" -> AuditKind.READ
                "POST" -> if ("/actions/" in path) AuditKind.ACTION else AuditKind.CREATE
                "PUT", "PATCH" -> AuditKind.UPDATE
                "DELETE" -> AuditKind.DELETE
                else -> AuditKind.ACTION
            }
    }
}

/** The tenant a refused host principal named: by id (header) or by the label of the host name. */
public data class NamedTenant(
    val tenantId: UUID? = null,
    val slug: String? = null,
)

/** Records the tenant switches of host principals (hub `spec/audit.md` section 1). */
public class TenantSwitchAuditor(
    private val factory: AuditEntryFactory,
    private val writer: OutboxWriter,
    private val limiter: DeniedAuditLimiter,
    private val directory: TenantDirectory,
    private val clock: Clock,
) {
    private val logger: System.Logger = System.getLogger(TenantSwitchAuditor::class.java.name)

    /**
     * Records an accepted switch durably and returns only when it is saved. Throws when it cannot be: the request then
     * fails with `503 Eolent.Unavailable`, because operator access to a tenant never goes unrecorded.
     */
    public fun recordAccepted(
        host: Caller,
        tenantId: UUID,
        operation: String?,
    ) {
        writer.write(listOf(factory.createTenantSwitch(host, tenantId, operation)))
    }

    /**
     * Records a refused switch: a host principal named a tenant without the switching permission. Best effort, never
     * throws. It looks the named tenant up, so it is called after the response is sent: the entry belongs to the named
     * tenant when that exists and to no tenant otherwise, and the response must not depend on which.
     */
    @Suppress("TooGenericExceptionCaught")
    public fun recordRefused(
        host: Caller,
        named: NamedTenant,
        operation: String?,
    ) {
        try {
            require(host.kind == PrincipalKind.HOST) { "Only a host principal switches tenants." }
            // A name that matches no tenant gives a host entry, which reveals nothing about a tenant that does not exist.
            val found = named.tenantId?.let(directory::findById) ?: named.slug?.let(directory::findBySlug)
            val decision = limiter.admit(host, found?.id, AuditKind.TENANT_SWITCH, operation, clock.instant())
            writeDecision(factory, writer, decision) { factory.createDenied(host, found?.id, AuditKind.TENANT_SWITCH, operation, null) }
        } catch (exception: Exception) {
            logger.log(System.Logger.Level.WARNING, "The audit entry of a refused tenant switch could not be recorded", exception)
        }
    }
}

// The summary of the window that ended comes first, then the attempt's own entry when the limit lets it through. The
// limiter has already closed the window, so a summary is written even when the attempt's own entry cannot be built;
// that failure is then thrown for the caller to log.
private fun writeDecision(
    factory: AuditEntryFactory,
    writer: OutboxWriter,
    decision: DeniedAuditLimiter.Decision,
    entry: () -> EventEnvelope,
) {
    val envelopes = mutableListOf<EventEnvelope>()
    decision.summary?.let { envelopes += factory.createDenied(it.caller, it.tenantId, it.kind, it.operation, null, it.count) }
    val own = if (decision.record) runCatching(entry) else null
    own?.getOrNull()?.let { envelopes += it }
    if (envelopes.isNotEmpty()) writer.write(envelopes)
    own?.exceptionOrNull()?.let { throw it }
}
