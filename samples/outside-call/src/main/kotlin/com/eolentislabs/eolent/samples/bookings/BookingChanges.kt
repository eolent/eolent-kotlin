package com.eolentislabs.eolent.samples.bookings

import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.outbox.Outbox
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/** Changes a booking and records the audit entry of the change, both part of the caller's unit of work. */
class BookingChanges(
    private val audit: AuditTrail,
) {
    // docs: begin audit
    fun apply(
        booking: Booking,
        outbox: Outbox,
        change: Booking.() -> Unit,
    ) {
        val before = shown(booking)
        booking.change()
        audit.recordChange(
            outbox,
            "bookings",
            "Booking",
            AuditKind.UPDATE,
            booking.id.toString(),
            AuditChanges.between(before, shown(booking)),
        )
    }
    // docs: end audit

    private fun shown(booking: Booking): ObjectNode =
        JsonNodeFactory.instance.objectNode().apply {
            put("item", booking.item)
            put("note", booking.note)
            put("state", booking.state.name)
            put("reference", booking.reference)
            put("supplierNumber", booking.supplierNumber)
        }
}
