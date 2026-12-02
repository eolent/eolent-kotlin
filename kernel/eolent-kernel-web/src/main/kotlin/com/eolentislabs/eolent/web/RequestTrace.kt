package com.eolentislabs.eolent.web

import com.eolentislabs.eolent.kernel.events.TraceContext
import com.eolentislabs.eolent.kernel.events.TraceContextSource
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter

/**
 * The W3C trace context of the current request: the request's own `traceparent` when it sends a valid one, otherwise a
 * new trace. It is the `traceId` of error responses (hub `spec/error-format.md` section 1), the audit `traceId` and the
 * `traceparent` of the events the request causes. A [ScopedValue], like the tenant context.
 */
public object RequestTrace {
    private val TRACE: ScopedValue<TraceContext> = ScopedValue.newInstance()

    /** The trace of this request, or null outside one. */
    public val current: TraceContext? get() = if (TRACE.isBound) TRACE.get() else null

    /** The trace a request with these headers belongs to. */
    public fun of(
        traceparent: String?,
        tracestate: String?,
    ): TraceContext =
        traceparent
            ?.trim()
            ?.takeIf(TraceContext::isValidTraceparent)
            ?.let { TraceContext(it, tracestate?.takeIf { state -> state.isNotBlank() }) } ?: TraceContext.newTrace()

    /** Runs [block] with [trace] as the current trace. */
    public fun <T> run(
        trace: TraceContext,
        block: () -> T,
    ): T = ScopedValue.where(TRACE, trace).call<T, Exception> { block() }

    /**
     * The request attribute that also holds the trace, for the servlet container's error dispatch, which runs after the
     * filter's scope has ended.
     */
    public val ATTRIBUTE: String = RequestTrace::class.java.name

    /** The trace of [request]: the bound one, the one its first dispatch stored, or one from its headers. */
    public fun of(request: jakarta.servlet.http.HttpServletRequest): TraceContext =
        current
            ?: request.getAttribute(ATTRIBUTE) as? TraceContext
            ?: of(request.getHeader("traceparent"), request.getHeader("tracestate"))

    /**
     * Runs [block] on a new virtual thread, after the request's answer, with the trace of [request] bound: a scoped value
     * is not inherited by a thread started this way, so the trace is captured here and bound again there. Tenant and
     * caller are not bound; the block takes them as values.
     *
     * At most [BACKGROUND_LIMIT] blocks run at once, so a burst of refusals cannot open as many concurrent writes. Beyond
     * that the block is dropped and the drop logged: these are best-effort audit entries (hub `spec/audit.md` section 1).
     */
    public fun inBackground(
        request: jakarta.servlet.http.HttpServletRequest,
        block: () -> Unit,
    ) {
        val trace = of(request)
        if (!BACKGROUND.tryAcquire()) {
            LOG.log(System.Logger.Level.WARNING, "A best-effort audit entry was dropped: $BACKGROUND_LIMIT are already being written")
            return
        }
        try {
            Thread.ofVirtual().start {
                try {
                    run(trace, block)
                } finally {
                    BACKGROUND.release()
                }
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            // The thread did not start: its permit is given back, so the limit stays exact.
            BACKGROUND.release()
            throw failure
        }
    }

    /** How many background blocks run at once. */
    public const val BACKGROUND_LIMIT: Int = 64
    private val BACKGROUND = java.util.concurrent.Semaphore(BACKGROUND_LIMIT)
    private val LOG: System.Logger = System.getLogger(RequestTrace::class.java.name)

    /** The source the event factory reads: the trace of the current request. */
    public val SOURCE: TraceContextSource = TraceContextSource { current }
}

/** Binds [RequestTrace] for the whole request, before any other filter of Eolent. */
public class RequestTraceFilter : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val trace = RequestTrace.of(request.getHeader("traceparent"), request.getHeader("tracestate"))
        request.setAttribute(RequestTrace.ATTRIBUTE, trace)
        RequestTrace.run(trace) { chain.doFilter(request, response) }
    }
}
