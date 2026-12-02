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
        private const val VERSION_00_LENGTH = 55
        private val FORMAT = Regex("([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}")
        private val random = SecureRandom()

        /**
         * True for a traceparent as W3C Trace Context section 3.2 parses it: four lowercase hex fields, neither id all
         * zeros, and a version other than `ff`. Version `00` is exactly these fields. A later version is parsed as version
         * `00` and may continue after a `-`, so a receiver keeps the trace of a newer sender.
         */
        public fun isValidTraceparent(value: String): Boolean {
            if (value.length < VERSION_00_LENGTH) return false
            val match = FORMAT.matchEntire(value.substring(0, VERSION_00_LENGTH)) ?: return false
            val (version, traceId, parentId) = match.destructured
            val rest = value.substring(VERSION_00_LENGTH)
            val layout = if (version == "00") rest.isEmpty() else version != "ff" && (rest.isEmpty() || rest.startsWith("-"))
            return layout && traceId.any { it != '0' } && parentId.any { it != '0' }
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
