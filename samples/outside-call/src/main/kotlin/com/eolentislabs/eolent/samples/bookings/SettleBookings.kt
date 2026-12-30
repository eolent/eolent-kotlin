package com.eolentislabs.eolent.samples.bookings

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobContext
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailureKind
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Settles the bookings left in flight (no answer, or the process stopped) by asking the supplier with our reference. It
 * runs per tenant and is safe to run again.
 */
class SettleBookings(
    private val unitOfWork: UnitOfWork,
    private val store: BookingStore,
    private val answers: BookingAnswers,
    private val supplier: Supplier,
    private val clock: Clock,
) : EolentJob {
    // docs: begin job
    private val logger = System.getLogger(SettleBookings::class.java.name)

    override fun run(context: JobContext) {
        var unanswered = 0
        for (booking in toAsk(clock.instant().truncatedTo(ChronoUnit.MICROS))) {
            context.checkNotCancelled()
            try {
                settle(booking)
            } catch (failure: OutgoingCallFailure) {
                // Nothing is known about this booking, so nothing changes. The others are still asked about.
                unanswered++
                leftInFlight(booking, "${failure.kind}, status ${failure.status}")
                // The next call would fare no better.
                if (failure.kind in NOTHING_WAS_SENT) break
            } catch (_: UnreadableAnswerException) {
                unanswered++
                leftInFlight(booking, "an answer that cannot be read")
            }
        }
        if (unanswered > 0) {
            // The run fails, so the scheduler retries it and it shows among the failed runs.
            throw PlatformException(PlatformErrors.UNAVAILABLE, "The supplier could not be asked about every booking.")
        }
    }

    // Page after page, the longest unasked first. Each is marked before its question, so whatever comes of it, another
    // is first next time.
    private fun toAsk(started: Instant): Sequence<Booking> =
        sequence {
            var page = page(started, null)
            while (page.isNotEmpty()) {
                for (booking in page) {
                    unitOfWork.run { store.markAsked(booking.id, started) }
                    yield(booking)
                }
                page = if (page.size < PAGE_SIZE) emptyList() else page(started, page.last())
            }
        }.take(MOST_PER_RUN)

    private fun page(
        started: Instant,
        after: Booking?,
    ): List<Booking> = unitOfWork.run { store.inFlight(started - SETTLE_AFTER, started, after, PAGE_SIZE) }

    private fun settle(booking: Booking) {
        val number = supplier.find(checkNotNull(booking.reference))
        // "No booking with this reference", asked long after the call, means that it never arrived.
        val answer = number?.let(SupplierAnswer::Booked) ?: SupplierAnswer.NotBooked
        answers.record(booking.id, booking.sending, answer)
    }

    // Never the answer's body or the exception's text: they may hold personal data.
    private fun leftInFlight(
        booking: Booking,
        reason: String,
    ) {
        logger.log(System.Logger.Level.WARNING, "Booking ${booking.id} is still in flight: $reason")
        report(booking)
    }
    // docs: end job

    private fun report(seen: Booking) {
        val sentAt = seen.sentAt ?: return
        if (seen.reportedAt != null || sentAt > clock.instant() - REPORT_AFTER) return
        unitOfWork.runRetryingConflicts { outbox ->
            val booking = store.find(seen.id)
            if (booking != null && booking.state == BookingState.IN_FLIGHT && booking.reportedAt == null) {
                booking.reportedAt = clock.instant()
                outbox.publish(
                    "bookings.booking.unsettled",
                    mapOf("bookingId" to booking.id, "reference" to booking.reference),
                    booking.id.toString(),
                )
            }
        }
    }

    companion object {
        /** Longer than the whole call of a request can take, so a booking still on its way is not judged. */
        val SETTLE_AFTER: Duration = Duration.ofMinutes(5)

        /** After this long with no answer to the question, a person is told. */
        val REPORT_AFTER: Duration = Duration.ofDays(1)

        private const val PAGE_SIZE = 100

        /** One run asks about this many at most; the next run goes on with those not asked for the longest. */
        const val MOST_PER_RUN = 1000

        private val NOTHING_WAS_SENT = setOf(OutgoingCallFailureKind.NotConfigured, OutgoingCallFailureKind.CircuitOpen)
    }
}
