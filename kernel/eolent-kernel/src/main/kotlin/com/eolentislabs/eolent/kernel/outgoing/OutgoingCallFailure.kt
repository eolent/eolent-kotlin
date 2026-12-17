package com.eolentislabs.eolent.kernel.outgoing

import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors

/**
 * How an outgoing call failed, as far as the caller can tell what the other side did (`docs/integrations.md`). It is in the
 * core kernel, not in `eolent-kernel-http`, so that a use case of the application layer can catch [OutgoingCallFailure]
 * and switch on its kind (hub plan `collection-actions-and-failure-kinds`, decisions 4 and 5).
 */
public enum class OutgoingCallFailureKind {
    /**
     * The client could not send the call: no base address (or a base-address setting without an absolute address), a
     * setting of its credential or of a required header without a value, or a target address the client may not reach.
     * Nothing was sent; an operator's setting is missing or wrong.
     */
    NotConfigured,

    /**
     * The circuit breaker of the client is open and rejected the call before it was sent: the other side did nothing.
     * Only a refused first attempt is this kind: when the breaker opens between the retries of a call, the call ends with
     * the outcome of the attempt before (its 5xx answer, [Refused] for `retrieve()`, or [NoAnswer]).
     */
    CircuitOpen,

    /**
     * No answer came: a timeout, or a connection that could not be made or was lost. The request may have left, so the
     * other side may have done the work: read its state, or repeat only a call that carries the service's idempotency key.
     */
    NoAnswer,

    /**
     * The other side answered with a status that is not a success: [OutgoingCallFailure.status] and
     * [OutgoingCallFailure.responseBody] say what it answered.
     */
    Refused,
}

/**
 * An outgoing call of a client of `EolentHttpClients` (`eolent-kernel-http`) failed (hub plan
 * `client-of-an-outside-service`, decision 4). The application switches on [kind]; the exception of the HTTP or
 * resilience library that caused it is the [cause], for the log, and is not part of the contract. The caller's own
 * cancellation (the calling thread interrupted) is not such a failure: it stays what the interruption raised, with the
 * thread's interrupt status set.
 *
 * It is `503 Eolent.Unavailable` (with `Retry-After`) when the application does not catch it, as every failure of an
 * outgoing call was before the kinds; the message is for the log and never reaches the caller of the API.
 */
public class OutgoingCallFailure(
    /** How the call failed. */
    public val kind: OutgoingCallFailureKind,
    /** What happened, naming the client; never a credential, a query or a body. */
    message: String,
    cause: Throwable? = null,
    /** The name the client was created with; empty when it is not known. */
    public val client: String = "",
    /** For [OutgoingCallFailureKind.Refused], the status of the answer. */
    public val status: Int? = null,
    /**
     * For [OutgoingCallFailureKind.Refused], the start of the body of the answer (at most
     * `OutgoingResponses.MAX_BODY_LENGTH` characters, `eolent-kernel-http`), or null when it could not be read. It may hold
     * personal data: do not log it or pass it to a browser as it is.
     */
    public val responseBody: String? = null,
) : EolentException(PlatformErrors.UNAVAILABLE, message, cause)
