package com.eolentislabs.eolent.samples.bookings

import jakarta.persistence.EntityManager
import java.time.Instant
import java.util.UUID

/** [BookingStore] on JPA; the tenant of the scope filters every read. */
class JpaBookingStore(
    private val em: EntityManager,
) : BookingStore {
    override fun find(id: UUID): Booking? = em.find(Booking::class.java, id)

    override fun add(booking: Booking) = em.persist(booking)

    override fun inFlightSince(
        before: Instant,
        limit: Int,
    ): List<Booking> =
        em
            .createQuery(
                "select b from Booking b where b.state = :state and b.sentAt < :before order by b.sentAt",
                Booking::class.java,
            ).setParameter("state", BookingState.IN_FLIGHT)
            .setParameter("before", before)
            .setMaxResults(limit)
            .resultList
}
