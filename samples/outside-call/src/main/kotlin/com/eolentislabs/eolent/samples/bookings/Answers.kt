package com.eolentislabs.eolent.samples.bookings

import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailureKind
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import java.util.UUID

/** What is known about a booking at the supplier. */
sealed interface SupplierAnswer {
    data class Booked(
        val number: String,
    ) : SupplierAnswer

    data object Refused : SupplierAnswer

    /** The supplier certainly does not have it. */
    data object NotBooked : SupplierAnswer

    /** The supplier may have it. */
    data object Unknown : SupplierAnswer
}

private const val CONFLICT = 409
private const val REQUEST_TIMEOUT = 408
private const val TOO_MANY_REQUESTS = 429
private val CLIENT_ERRORS = 400..499

// docs: begin failures

/** What a failed call to book says. Only a failure that proves that nothing was booked may say so. */
fun answerOf(failure: OutgoingCallFailure): SupplierAnswer =
    when (failure.kind) {
        // Nothing was sent.
        OutgoingCallFailureKind.NotConfigured, OutgoingCallFailureKind.CircuitOpen -> {
            SupplierAnswer.NotBooked
        }

        OutgoingCallFailureKind.NoAnswer -> {
            SupplierAnswer.Unknown
        }

        OutgoingCallFailureKind.Refused -> {
            when (failure.status) {
                // The status the supplier documents for "no".
                CONFLICT -> SupplierAnswer.Refused

                // 408 and 429 prove nothing for certain.
                REQUEST_TIMEOUT, TOO_MANY_REQUESTS -> SupplierAnswer.Unknown

                // The request itself was turned away (a bad credential, a bad request).
                in CLIENT_ERRORS -> SupplierAnswer.NotBooked

                // A 5xx: a gateway or a crash after the work answers like this too.
                else -> SupplierAnswer.Unknown
            }
        }
    }
// docs: end failures

/** The second commit, shared by the use case and the job. */
class BookingAnswers(
    private val unitOfWork: UnitOfWork,
    private val store: BookingStore,
    private val changes: BookingChanges,
) {
    // docs: begin second-commit
    fun record(
        id: UUID,
        sending: Int,
        answer: SupplierAnswer,
    ): Booking =
        unitOfWork.runRetryingConflicts { outbox ->
            // Loaded again: the row of the first commit is stale, another writer may have changed it since.
            val booking = store.find(id) ?: throw NotFoundException()
            // Settled by someone else, or sent again since: this answer is not stored.
            if (booking.state == BookingState.IN_FLIGHT && booking.sending == sending) {
                when (answer) {
                    is SupplierAnswer.Booked -> {
                        changes.apply(booking, outbox) { confirm(answer.number) }
                        outbox.publish(
                            "bookings.booking.confirmed",
                            mapOf("bookingId" to booking.id, "supplierNumber" to answer.number),
                            booking.id.toString(),
                        )
                    }

                    SupplierAnswer.Refused -> {
                        changes.apply(booking, outbox) { refuse() }
                        outbox.publish("bookings.booking.refused", mapOf("bookingId" to booking.id), booking.id.toString())
                    }

                    SupplierAnswer.NotBooked -> {
                        changes.apply(booking, outbox) { reopen() }
                    }

                    // It stays in flight.
                    SupplierAnswer.Unknown -> {}
                }
            }
            booking
        }
    // docs: end second-commit
}
