package com.eolentislabs.eolent.samples.bookings

import com.eolentislabs.eolent.http.EolentHttpClients
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.jobs.JobContext
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.jobs.JobTrigger
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class MovedClock(
    @Volatile var now: Instant,
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(by: Duration) {
        now += by
    }
}

private class ProcessStopped : RuntimeException()

/**
 * The example of docs/integrations.md, "A call between two commits", on this run's database (-Peolent.db): a booking
 * that is confirmed at a supplier, with the cases that are easy to get wrong.
 */
@SpringBootTest(classes = [BookingsApp::class])
class OutsideCallTest
    @Autowired
    constructor(
        private val real: UnitOfWork,
        private val rows: BookingStore,
        private val audit: AuditTrail,
        private val clients: EolentHttpClients,
        @param:Qualifier("settleBookings") private val registration: JobRegistration,
        private val em: EntityManager,
        private val jdbc: JdbcTemplate,
    ) {
        private val clock = MovedClock(Instant.parse("2026-12-07T10:00:00Z"))

        // The next unit of work does not run: the process is gone.
        @Volatile private var stop = false

        // Runs once, after a unit of work has loaded a row and before it commits.
        @Volatile private var meanwhile: (() -> Unit)? = null
        private var loads = 0

        private val unitOfWork =
            object : UnitOfWork by real {
                override fun <T> runRetryingConflicts(work: (Outbox) -> T): T {
                    if (stop) {
                        stop = false
                        throw ProcessStopped()
                    }
                    return real.runRetryingConflicts(work)
                }
            }

        private val store =
            object : BookingStore by rows {
                override fun find(id: UUID): Booking? {
                    loads++
                    return rows.find(id).also { meanwhile?.also { meanwhile = null }?.invoke() }
                }
            }

        private lateinit var confirm: ConfirmBooking
        private lateinit var answers: BookingAnswers
        private lateinit var job: SettleBookings

        @BeforeEach
        fun setUp() {
            jdbc.update("delete from eolent_outbox")
            jdbc.update("delete from bookings_booking")
            supplier.reset()
            // A client per test: its circuit breaker counts the failures of one test only.
            val client = SupplierClient(clients, supplier.baseUrl)
            val changes = BookingChanges(audit)
            answers = BookingAnswers(unitOfWork, store, changes)
            confirm = ConfirmBooking(unitOfWork, store, changes, answers, client, clock)
            job = SettleBookings(unitOfWork, store, answers, client, clock)
        }

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(TENANT.id, block)

        private fun add(): UUID =
            inTenant {
                val booking = Booking(UUID.randomUUID(), "a room")
                real.run { rows.add(booking) }
                booking.id
            }

        private fun confirm(id: UUID): Booking = inTenant { confirm.run(id) }

        private fun find(id: UUID): Booking = inTenant { real.run { rows.find(id)!! } }

        // As the scheduler runs it: in the tenant, without a caller.
        private fun settle() =
            inTenant {
                job.run(
                    JobContext(
                        registration.name,
                        UUID.randomUUID(),
                        TENANT.id,
                        clock.now,
                        JobTrigger.SCHEDULE,
                        1,
                        clock.now.plusSeconds(60),
                    ) {
                        false
                    },
                )
            }

        // What was published: a module event by its type, an audit entry as "audit:<kind>".
        private fun published(): List<String> =
            jdbc
                .queryForList("select type, json from eolent_outbox")
                .map { row ->
                    val type = row["type"] as String
                    if (type.startsWith("bookings.")) {
                        type
                    } else {
                        "audit:" + Regex(""""kind"\s*:\s*"(\w+)"""").find(row["json"].toString())!!.groupValues[1]
                    }
                }.sorted()

        @Test
        fun `a booking the supplier takes is confirmed and leaves its entries and one event`() {
            val id = add()

            val booking = confirm(id)

            assertEquals(BookingState.CONFIRMED, booking.state)
            assertEquals("S-1", booking.supplierNumber)
            assertEquals("BK-$id", booking.reference)
            assertEquals(1, supplier.posts.get())
            // Marked in flight; the answer stored, with its event.
            assertEquals(listOf("audit:update", "audit:update", "bookings.booking.confirmed"), published())
        }

        @Test
        fun `a booking the supplier refuses is refused`() {
            val id = add()
            supplier.mode = Behaviour.REFUSE

            assertEquals(BookingState.REFUSED, confirm(id).state)
            assertEquals(BookingState.REFUSED, confirm(id).state)

            assertEquals(1, supplier.posts.get())
            assertEquals(1, published().count { it == "bookings.booking.refused" })
        }

        @Test
        fun `without an answer the booking stays in flight and nothing claims success`() {
            for (behaviour in listOf(Behaviour.LOSE_THE_ANSWER, Behaviour.FAIL_AFTER_THE_WORK)) {
                supplier.reset()
                jdbc.update("delete from eolent_outbox")
                val id = add()
                supplier.mode = behaviour

                assertEquals(BookingState.IN_FLIGHT, confirm(id).state, "$behaviour")
                assertEquals(BookingState.IN_FLIGHT, confirm(id).state, "$behaviour")

                assertEquals(1, supplier.posts.get(), "$behaviour")
                assertTrue(published().none { it.startsWith("bookings.") }, "$behaviour")
            }
        }

        @Test
        fun `a call that certainly booked nothing leaves the booking open, to be sent again under the same reference`() {
            val id = add()
            supplier.mode = Behaviour.TURN_AWAY

            assertFailsWith<OutgoingCallFailure> { confirm(id) }
            val open = find(id)
            assertEquals(BookingState.OPEN, open.state)

            supplier.mode = Behaviour.BOOK
            val booking = confirm(id)

            assertEquals(BookingState.CONFIRMED, booking.state)
            assertEquals(open.reference, booking.reference)
        }

        @Test
        fun `when the process stops between the call and the second commit, the job finishes the booking`() {
            val id = add()
            // The supplier books; the process is gone before the answer is committed.
            supplier.onBooked = { stop = true }
            assertFailsWith<ProcessStopped> { confirm(id) }
            assertEquals(BookingState.IN_FLIGHT, find(id).state)

            // Too early to judge: the job leaves it alone.
            settle()
            assertEquals(BookingState.IN_FLIGHT, find(id).state)
            assertEquals(0, supplier.gets.get())

            clock.advance(SettleBookings.SETTLE_AFTER.plusSeconds(1))
            settle()
            settle()

            val booking = find(id)
            assertEquals(BookingState.CONFIRMED, booking.state)
            assertEquals("S-1", booking.supplierNumber)
            assertEquals(1, supplier.posts.get())
            assertEquals(1, supplier.gets.get())
            assertEquals(1, published().count { it == "bookings.booking.confirmed" })
        }

        @Test
        fun `a booking the supplier never received is opened again by the job`() {
            val id = add()
            supplier.mode = Behaviour.NEVER_ARRIVES
            confirm(id)

            clock.advance(SettleBookings.SETTLE_AFTER.plusSeconds(1))
            settle()

            assertEquals(BookingState.OPEN, find(id).state)
        }

        @Test
        fun `while the supplier cannot be asked the job fails, and after a day tells a person once`() {
            val id = add()
            supplier.mode = Behaviour.LOSE_THE_ANSWER
            confirm(id)
            supplier.down = true

            clock.advance(SettleBookings.SETTLE_AFTER.plusSeconds(1))
            assertFailsWith<RuntimeException> { settle() }
            assertEquals(0, published().count { it == "bookings.booking.unsettled" })

            clock.advance(SettleBookings.REPORT_AFTER)
            assertFailsWith<RuntimeException> { settle() }
            assertFailsWith<RuntimeException> { settle() }

            assertEquals(BookingState.IN_FLIGHT, find(id).state)
            assertEquals(1, published().count { it == "bookings.booking.unsettled" })

            supplier.down = false
            settle()
            assertEquals(BookingState.CONFIRMED, find(id).state)
        }

        @Test
        fun `when another writer changes the row, the commit is repeated and the call is not`() {
            val id = add()
            // The other writer commits after the second step has loaded the row and before it commits.
            supplier.onBooked = {
                meanwhile = {
                    Executors.newVirtualThreadPerTaskExecutor().use { other ->
                        other.submit { inTenant { real.run { em.find(Booking::class.java, id).note = "window seat" } } }.get()
                    }
                }
            }

            val booking = confirm(id)

            // The first commit's load, and two of the second's: the one that lost and its repeat.
            assertEquals(3, loads)
            assertEquals(BookingState.CONFIRMED, booking.state)
            assertEquals("window seat", find(id).note)
            assertEquals(1, supplier.posts.get())
            assertEquals(1, published().count { it == "bookings.booking.confirmed" })
        }

        @Test
        fun `an answer that comes after someone else settled the booking is stored once`() {
            val id = add()
            supplier.onBooked = {
                clock.advance(SettleBookings.SETTLE_AFTER.plusSeconds(1))
                // On the supplier's thread, which has no tenant of its own.
                settle()
            }

            assertEquals(BookingState.CONFIRMED, confirm(id).state)
            assertEquals(1, published().count { it == "bookings.booking.confirmed" })
        }

        @Test
        fun `a late answer of an earlier sending does not touch the booking that was sent again`() {
            val id = add()
            supplier.mode = Behaviour.NEVER_ARRIVES
            confirm(id)
            clock.advance(SettleBookings.SETTLE_AFTER.plusSeconds(1))
            settle()
            confirm(id)

            val booking = inTenant { answers.record(id, 1, SupplierAnswer.Refused) }

            assertEquals(BookingState.IN_FLIGHT, booking.state)
            assertEquals(2, booking.sending)
        }

        @Test
        fun `the same request sent twice makes one booking`() {
            val first = add()
            confirm(first)
            confirm(first)
            assertEquals(1, supplier.posts.get())
            assertEquals(1, supplier.bookings.size)

            val second = add()
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                (1..4).map { pool.submit { confirm(second) } }.forEach { it.get() }
            }
            assertEquals(2, supplier.posts.get())
            assertEquals(2, supplier.bookings.size)
            assertEquals(BookingState.CONFIRMED, find(second).state)
        }

        companion object {
            private val supplier = ScriptedSupplier()

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
