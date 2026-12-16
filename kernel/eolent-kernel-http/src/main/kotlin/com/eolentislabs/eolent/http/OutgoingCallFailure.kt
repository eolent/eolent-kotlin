package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpResponse
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/** How an outgoing call failed, as far as the caller can tell what the other side did (`docs/integrations.md`). */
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
 * An outgoing call of a client of [EolentHttpClients] failed (hub plan `client-of-an-outside-service`, decision 4). The
 * application switches on [kind]; the exception of the HTTP or resilience library that caused it is the [cause], for the
 * log, and is not part of the contract. The caller's own cancellation (the calling thread interrupted) is not such a
 * failure: it stays what the interruption raised, with the thread's interrupt status set.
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
     * [OutgoingResponses.MAX_BODY_LENGTH] characters), or null when it could not be read. It may hold personal data: do
     * not log it or pass it to a browser as it is.
     */
    public val responseBody: String? = null,
) : EolentException(PlatformErrors.UNAVAILABLE, message, cause)

/** Turns an answer that is not a success into [OutgoingCallFailureKind.Refused]. */
public object OutgoingResponses {
    /** The most characters of a refused answer's body that [OutgoingCallFailure.responseBody] keeps. */
    public const val MAX_BODY_LENGTH: Int = 16 * 1024

    /**
     * Returns [response] when its status is a success (`2xx`); otherwise throws [OutgoingCallFailure] of the kind
     * [OutgoingCallFailureKind.Refused] with the status and the start of the body. For `exchange { request, response -> }`
     * and for an answer that `onStatus` let through: `retrieve()` of a client of [EolentHttpClients] already does it. A
     * redirect (`3xx`, which the clients never follow) is a refusal too. The caller still closes the response.
     */
    @JvmStatic
    @JvmOverloads
    public fun ensureSuccessOrThrow(
        response: ClientHttpResponse,
        request: HttpRequest? = null,
        client: String? = null,
    ): ClientHttpResponse {
        if (response.statusCode.is2xxSuccessful) return response
        throw refused(response, request, client ?: request?.attributes?.get(OutgoingCalls.CLIENT) as? String)
    }

    internal fun refused(
        response: ClientHttpResponse,
        request: HttpRequest?,
        client: String?,
    ): OutgoingCallFailure {
        val status = response.statusCode.value()
        val call = request?.let { "${it.method.name()} ${it.uri.rawPath.ifEmpty { "/" }}" } ?: "The call"
        val who = client?.let { " of the client \"$it\"" }.orEmpty()
        val reason =
            runCatching { response.statusText }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { " $it" }
                .orEmpty()
        return OutgoingCallFailure(
            OutgoingCallFailureKind.Refused,
            "$call$who was answered $status$reason: the other side refused it.",
            client = client.orEmpty(),
            status = status,
            responseBody = readStart(response),
        )
    }

    // The start of the body, in the charset of the answer (UTF-8 when it names none or one that is unknown). A body that
    // cannot be read is null: the status is what the caller needs most.
    private fun readStart(response: ClientHttpResponse): String? =
        try {
            val charset: Charset = runCatching { response.headers.contentType?.charset }.getOrNull() ?: StandardCharsets.UTF_8
            InputStreamReader(response.body, charset).use { reader ->
                val buffer = CharArray(MAX_BODY_LENGTH)
                var read = 0
                while (read < buffer.size) {
                    val count = reader.read(buffer, read, buffer.size - read)
                    if (count < 0) break
                    read += count
                }
                String(buffer, 0, read)
            }
        } catch (_: IOException) {
            null
        } catch (_: OutgoingCallFailure) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
}
