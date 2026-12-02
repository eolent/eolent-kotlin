package com.eolentislabs.eolent.kernel.events

import java.security.SecureRandom

/**
 * A W3C trace context (https://www.w3.org/TR/trace-context/): the `traceparent` of the request or job that caused an
 * event, and the `tracestate` that may accompany it (hub `spec/events.md` section 3).
 */
public data class TraceContext(
    val traceparent: String,
    val tracestate: String? = null,
) {
    init {
        require(isValidTraceparent(traceparent)) { "\"$traceparent\" is not a W3C traceparent." }
    }

    /** The 32 hex digits of the trace id: the audit `traceId` of the same request. */
    val traceId: String get() = traceparent.substring(TRACE_ID_START, TRACE_ID_END)

    public companion object {
        private const val TRACE_ID_START = 3
        private const val TRACE_ID_END = 35
        private const val TRACE_ID_BYTES = 16
        private const val SPAN_ID_BYTES = 8
        private val FORMAT = Regex("[0-9a-f]{2}-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}")
        private val random = SecureRandom()

        /**
         * True for a traceparent in the version `00` format: four lowercase hex fields, the version not `ff`, and neither id
         * all zeros. A traceparent of a later version that adds fields is not accepted; the events this kernel writes and
         * reads use version `00`.
         */
        public fun isValidTraceparent(value: String): Boolean {
            val match = FORMAT.matchEntire(value) ?: return false
            val (traceId, parentId) = match.destructured
            return !value.startsWith("ff") && traceId.any { it != '0' } && parentId.any { it != '0' }
        }

        /** A new trace, for an event that is caused by no traced request or job, so it still carries a valid traceparent. */
        public fun newTrace(): TraceContext = TraceContext("00-${hex(TRACE_ID_BYTES)}-${hex(SPAN_ID_BYTES)}-00")

        private fun hex(bytes: Int): String {
            while (true) {
                val value = ByteArray(bytes).also(random::nextBytes).toHexString()
                if (value.any { it != '0' }) return value
            }
        }
    }
}

/**
 * Supplies the trace context of the current request or job, or null when there is none. The web layer plugs in the
 * application's tracing; the default has none, so every event starts a new trace.
 */
public fun interface TraceContextSource {
    public fun current(): TraceContext?

    public companion object {
        public val NONE: TraceContextSource = TraceContextSource { null }
    }
}
