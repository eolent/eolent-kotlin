package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailureKind
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpResponse
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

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
