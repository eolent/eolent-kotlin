package com.eolentislabs.eolent.samples.bookings

import java.time.Instant
import java.util.UUID

/** The supplier, as the use case and the job see it. A call that fails throws `OutgoingCallFailure`. */
interface Supplier {
    /** Books the item under our reference and returns the supplier's number. */
    fun book(
        reference: String,
        item: String,
    ): String

    /** The supplier's number of the booking with our reference, or null when the supplier has none. */
    fun find(reference: String): String?
}

/** The rows of the current tenant; used inside a unit of work. */
interface BookingStore {
    fun find(id: UUID): Booking?

    fun add(booking: Booking)

    /** The bookings that have been in flight since before [before], the oldest first. */
    fun inFlightSince(
        before: Instant,
        limit: Int,
    ): List<Booking>
}
