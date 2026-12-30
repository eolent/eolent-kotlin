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

    // docs: begin paging
    override fun inFlight(
        sentBefore: Instant,
        askedBefore: Instant,
        after: Booking?,
        limit: Int,
    ): List<Booking> {
        val next = if (after == null) "" else " and (b.askedAt > :asked or (b.askedAt = :asked and b.id > :id))"
        val query =
            em
                .createQuery(
                    "select b from Booking b where b.state = :state and b.sentAt < :sent and b.askedAt < :before" +
                        "$next order by b.askedAt, b.id",
                    Booking::class.java,
                ).setParameter("state", BookingState.IN_FLIGHT)
                .setParameter("sent", sentBefore)
                .setParameter("before", askedBefore)
        if (after != null) query.setParameter("asked", after.askedAt).setParameter("id", after.id)
        return query.setMaxResults(limit).resultList
    }

    // One column, set in the database: no new version, so nobody's edit is refused for it.
    override fun markAsked(
        id: UUID,
        at: Instant,
    ) {
        em
            .createQuery("update Booking b set b.askedAt = :at where b.id = :id")
            .setParameter("at", at)
            .setParameter("id", id)
            .executeUpdate()
    }
    // docs: end paging
}
