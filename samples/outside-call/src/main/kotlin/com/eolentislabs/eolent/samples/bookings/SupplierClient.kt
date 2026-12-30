package com.eolentislabs.eolent.samples.bookings

import com.eolentislabs.eolent.http.EolentHttpClients
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import org.springframework.http.MediaType
import org.springframework.web.client.body
import java.time.Duration

/** The supplier over HTTP. The kernel's client gives the timeouts, never repeats the POST and names how a call failed. */
class SupplierClient(
    clients: EolentHttpClients,
    baseUrl: String,
) : Supplier {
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
        number(
            client
                .post()
                .uri("/bookings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(mapOf("reference" to reference, "item" to item))
                .retrieve()
                .body<Map<String, Any?>>(),
        )

    override fun find(reference: String): String? =
        try {
            number(
                client
                    .get()
                    .uri("/bookings/{reference}", reference)
                    .retrieve()
                    .body<Map<String, Any?>>(),
            )
        } catch (failure: OutgoingCallFailure) {
            if (failure.status != NOT_FOUND) throw failure
            null
        }

    private fun number(answer: Map<String, Any?>?): String = checkNotNull(answer?.get("number") as? String) { "No number." }
    // docs: end client

    private companion object {
        const val RETRY_MILLIS = 100L
        const val NOT_FOUND = 404
    }
}
