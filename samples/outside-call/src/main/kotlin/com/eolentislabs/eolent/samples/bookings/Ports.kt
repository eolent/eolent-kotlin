package com.eolentislabs.eolent.samples.bookings

import java.time.Instant
import java.util.UUID

/** The supplier answered with a success and a body that cannot be read. It carries no part of the body, which may hold personal data. */
class UnreadableAnswerException : RuntimeException("The supplier's answer cannot be read.")

/**
 * The supplier, as the use case and the job see it. A call that fails throws `OutgoingCallFailure`, an answer that
 * cannot be read [UnreadableAnswerException].
 */
interface Supplier {
    /** Books the item under our reference and returns the supplier's number. */
    fun book(
        reference: String,
        item: String,
    ): String

    /** The supplier's number of the booking with our reference, or null when the supplier says that it has no such booking. */
    fun find(reference: String): String?
}

/** The rows of the current tenant; used inside a unit of work. */
interface BookingStore {
    fun find(id: UUID): Booking?

    fun add(booking: Booking)

    /**
     * The bookings sent before [sentBefore], still in flight and last asked about before [askedBefore]: the longest
     * unasked first, then by id, from the one after [after].
     */
    fun inFlight(
        sentBefore: Instant,
        askedBefore: Instant,
        after: Booking?,
        limit: Int,
    ): List<Booking>

    /** Notes that the supplier is being asked about a booking. It is not a change of the booking. */
    fun markAsked(
        id: UUID,
        at: Instant,
    )
}
