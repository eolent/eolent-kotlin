package com.eolentislabs.eolent.samples.bookings

import com.eolentislabs.eolent.data.TenantScopedEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.time.Instant
import java.util.UUID

/** Where a booking stands with the supplier. */
enum class BookingState {
    /** Not booked at the supplier. */
    OPEN,

    /** Sent to the supplier and no answer stored: the supplier may or may not have it. */
    IN_FLIGHT,

    /** The supplier has it. */
    CONFIRMED,

    /** The supplier said no. */
    REFUSED,
}

/** Something that is booked at a supplier. */
@Entity
@Table(name = "bookings_booking")
open class Booking(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 200) open var item: String = "",
    @field:Column(length = 200) open var note: String? = null,
) : TenantScopedEntity() {
    @field:Version
    open var version: Long = 0

    @field:Enumerated(EnumType.STRING)
    @field:Column(nullable = false, length = 16)
    open var state: BookingState = BookingState.OPEN

    /** Our reference, given to the supplier with the booking and kept for good: the supplier books one reference once. */
    @field:Column(length = 64)
    open var reference: String? = null

    @field:Column(name = "supplier_number", length = 64)
    open var supplierNumber: String? = null

    @field:Column(name = "sent_at")
    open var sentAt: Instant? = null

    /** When the settle job last asked about it; until then, when it was sent. The job takes the longest unasked first. */
    @field:Column(name = "asked_at")
    open var askedAt: Instant? = null

    /** Which sending this is, from 1: an answer counts only for the sending it was asked about. */
    @field:Column(nullable = false)
    open var sending: Int = 0

    /** When a person was told that nothing could be learned about it for too long. */
    @field:Column(name = "reported_at")
    open var reportedAt: Instant? = null

    // docs: begin transitions
    fun send(now: Instant) {
        state = BookingState.IN_FLIGHT
        reference = reference ?: "BK-$id"
        sentAt = now
        askedAt = now
        sending += 1
        reportedAt = null
    }

    fun confirm(number: String) {
        state = BookingState.CONFIRMED
        supplierNumber = number
    }

    fun refuse() {
        state = BookingState.REFUSED
    }

    /** The supplier certainly does not have it, so it can be sent again, with the same reference. */
    fun reopen() {
        state = BookingState.OPEN
    }
    // docs: end transitions
}
