package com.eolentislabs.eolent.samples.bookings

import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Books a booking at the supplier: two commits with the call between them, and no transaction open during the call. */
class ConfirmBooking(
    private val unitOfWork: UnitOfWork,
    private val store: BookingStore,
    private val changes: BookingChanges,
    private val answers: BookingAnswers,
    private val supplier: Supplier,
    private val clock: Clock,
) {
    /**
     * Returns the booking as it now stands: `CONFIRMED`, `REFUSED`, or `IN_FLIGHT` when nothing is known yet. Asked
     * again, it calls the supplier only for a booking that is `OPEN`.
     */
    fun run(id: UUID): Booking {
        // docs: begin first-commit
        val (booking, send) =
            unitOfWork.runRetryingConflicts { outbox ->
                val booking = store.find(id) ?: throw NotFoundException()
                if (booking.state != BookingState.OPEN) {
                    booking to false // the same request again, or a second user: no second call
                } else {
                    // Of two requests at once one commits; the other loses the version race, runs again and finds the
                    // booking in flight.
                    changes.apply(booking, outbox) { send(clock.instant().truncatedTo(ChronoUnit.MICROS)) }
                    booking to true
                }
            }
        if (!send) return booking
        // docs: end first-commit

        // docs: begin call
        var failed: OutgoingCallFailure? = null
        val answer =
            try {
                SupplierAnswer.Booked(supplier.book(checkNotNull(booking.reference), booking.item))
            } catch (failure: OutgoingCallFailure) {
                failed = failure
                answerOf(failure)
            } catch (_: UnreadableAnswerException) {
                // It answered "yes" in a way nobody can read: it probably has the booking, and the job asks for the number.
                SupplierAnswer.Unknown
            }
        val settled = answers.record(id, booking.sending, answer)
        // Nothing was booked and the booking is open again: the caller gets the failure, a 503.
        if (answer == SupplierAnswer.NotBooked) throw checkNotNull(failed)
        return settled
        // docs: end call
    }
}
