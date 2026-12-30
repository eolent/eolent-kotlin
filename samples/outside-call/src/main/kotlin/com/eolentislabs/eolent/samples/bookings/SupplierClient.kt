package com.eolentislabs.eolent.samples.bookings

import com.eolentislabs.eolent.http.EolentHttpClients
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import org.springframework.http.MediaType
import org.springframework.web.client.RestClientException
import org.springframework.web.client.body
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/** The supplier over HTTP. The kernel's client gives the timeouts, never repeats the POST and names how a call failed. */
class SupplierClient(
    clients: EolentHttpClients,
    baseUrl: String,
) : Supplier {
    private val json = JsonMapper.builder().build()

    private val client =
        clients.client("supplier") {
            this.baseUrl = baseUrl
            retryBackoff = Duration.ofMillis(RETRY_MILLIS)
        }

    // docs: begin client
    override fun book(
        reference: String,
        item: String,
    ): String =
        number {
            client
                .post()
                .uri("/bookings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(mapOf("reference" to reference, "item" to item))
                .retrieve()
                .body<Map<String, Any?>>()
        }

    override fun find(reference: String): String? =
        try {
            number {
                client
                    .get()
                    .uri("/bookings/{reference}", reference)
                    .retrieve()
                    .body<Map<String, Any?>>()
            }
        } catch (failure: OutgoingCallFailure) {
            if (failure.status != NOT_FOUND || !saysNoBooking(failure.responseBody, reference)) throw failure
            null
        }

    // The supplier's own "no such booking". Any other 404 (a wrong address, a proxy) says nothing about the booking.
    private fun saysNoBooking(
        body: String?,
        reference: String,
    ): Boolean {
        val answer = runCatching { json.readTree(body.orEmpty()) }.getOrNull() ?: return false
        return answer.path("code").asString("") == "booking_not_found" &&
            answer.path("reference").asString("") == reference
    }

    private fun number(answer: () -> Map<String, Any?>?): String {
        val number =
            try {
                answer()?.get("number") as? String
            } catch (_: RestClientException) {
                null
            } catch (_: IllegalArgumentException) {
                null // a content type that names no known character set
            }
        if (number.isNullOrEmpty()) throw UnreadableAnswerException()
        return number
    }
    // docs: end client

    private companion object {
        const val RETRY_MILLIS = 100L
        const val NOT_FOUND = 404
    }
}
