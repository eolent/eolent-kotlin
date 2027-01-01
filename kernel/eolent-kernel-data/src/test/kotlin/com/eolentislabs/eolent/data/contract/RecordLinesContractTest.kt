package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.OwnedFilters
import com.eolentislabs.eolent.data.PersonOwnedEntity
import com.eolentislabs.eolent.data.RecordLineQueries
import com.eolentislabs.eolent.data.SoftDeletable
import com.eolentislabs.eolent.data.SoftDeleteFilters
import com.eolentislabs.eolent.data.SoftDeleteOperations
import com.eolentislabs.eolent.data.SoftDeleteTarget
import com.eolentislabs.eolent.data.SoftDeleteViews
import com.eolentislabs.eolent.data.SoftDeletion
import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.kernel.access.RecordScope
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.lines.LinesOf
import com.eolentislabs.eolent.kernel.lines.RecordLine
import com.eolentislabs.eolent.kernel.lines.RecordWithLines
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.Column
import jakarta.persistence.Embedded
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import org.hibernate.annotations.Filter
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** A record with lines: soft-deletable and owned by a person, so that every filter of a record is tried on its lines. */
@Entity
@Table(name = "contract_order")
@Filter(name = SoftDeleteFilters.NAME)
@Filter(name = OwnedFilters.PERSON, condition = "(:system = true or 'Contract.Orders.ReadAll' in (:held) or owner_user_id = :userId)")
open class ContractOrder(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var title: String = "",
    @field:Column(nullable = false, length = 64) open var etag: String = "",
) : PersonOwnedEntity(),
    SoftDeletable,
    RecordWithLines {
    override val writeAllPermission: String get() = "Contract.Orders.WriteAll"

    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0

    @field:Embedded
    override var deletion: SoftDeletion = SoftDeletion()

    override fun linesChanged() {
        etag = UUID.randomUUID().toString()
    }
}

@Entity
@Table(name = "contract_order_line")
@LinesOf(ContractOrder::class, module = "contract", entity = "OrderLine")
open class ContractOrderLine(
    @field:Id override var id: UUID = UUID(0, 0),
    @field:Column(name = "order_id", nullable = false) override var recordId: UUID = UUID(0, 0),
    @field:Column(nullable = false) override var position: Int = 0,
    @field:Column(nullable = false, length = 100) open var title: String = "",
) : TenantScopedEntity(),
    RecordLine

/** The shared data contract of records with lines (hub spec/lines.md): every database of the CI matrix runs it. */
@SpringBootTest(classes = [ContractApp::class])
class RecordLinesContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val em: EntityManager,
        private val jdbc: JdbcTemplate,
        private val operations: SoftDeleteOperations,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenant = ids.next()
        private val ann = RecordScope(ids.next(), emptySet())
        private val bob = RecordScope(ids.next(), emptySet())
        private val reader = RecordScope(ids.next(), emptySet(), setOf("Contract.Orders.ReadAll"))
        private val orders = SoftDeleteTarget(ContractOrder::class.java, "contract", "Order")

        @BeforeEach
        fun clear() {
            jdbc.update("delete from contract_order_line")
            jdbc.update("delete from contract_order")
        }

        private fun <T> within(
            scope: RecordScope = ann,
            inTenant: UUID = tenant,
            block: () -> T,
        ): T = TenantContext.inTenant(inTenant) { RecordScopes.run(scope) { block() } }

        private fun <T> work(
            scope: RecordScope = ann,
            block: () -> T,
        ): T = within(scope) { unitOfWork.run { block() } }

        private fun line(
            order: UUID,
            position: Int,
        ) = ContractOrderLine(ids.next(), order, position, "line $position")

        private fun create(lines: Int): UUID =
            work {
                val order = ContractOrder(ids.next(), "order", "first").also(em::persist)
                repeat(lines) { em.persist(line(order.id, it)) }
                order.id
            }

        private fun order(id: UUID): ContractOrder = em.find(ContractOrder::class.java, id)!!

        private fun lines(id: UUID) = RecordLineQueries.of(em, ContractOrderLine::class.java, id)

        private fun etag(id: UUID): String = work { order(id).etag }

        private fun rows(): Int = jdbc.queryForObject("select count(*) from contract_order_line", Int::class.java)!!

        @Test
        fun `every change of lines gives the record a new version, and nothing else does`() {
            val id = create(2)
            assertEquals("first", etag(id), "a new record keeps the version it was made with")
            val changes =
                listOf<() -> Unit>(
                    { em.persist(line(id, 2)) },
                    { lines(id).first().title = "changed" },
                    { lines(id).let { (a, b) -> a.position = 1.also { b.position = 0 } } },
                    { em.remove(lines(id).last()) },
                )
            for (change in changes) {
                val before = etag(id)
                work {
                    order(id)
                    change()
                }
                assertNotEquals(before, etag(id))
            }
            val before = etag(id)
            work {
                order(id)
                lines(id).forEach { it.title = it.title }
            }
            assertEquals(before, etag(id), "reading lines is no change")
        }

        @Test
        fun `a line saved without its record throws and writes nothing`() {
            val id = create(1)
            assertFailsWith<IllegalStateException> { work { em.persist(line(id, 1)) } }
            assertFailsWith<IllegalStateException> { work { lines(id).single().title = "changed" } }
            assertFailsWith<IllegalStateException> { work { em.remove(lines(id).single()) } }
            assertEquals(1, rows())
            assertEquals("first", etag(id))
        }

        @Test
        fun `a line does not move to another record`() {
            val id = create(1)
            val other = create(0)
            assertFailsWith<IllegalStateException> {
                work {
                    order(id)
                    order(other)
                    lines(id).single().recordId = other
                }
            }
            assertEquals(1, work { lines(id).size })
        }

        @Test
        fun `of two requests that write lines of one record at once, one wins and one is refused`() {
            val id = create(1)
            val both = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val results =
                    (1..2)
                        .map { n ->
                            pool.submit<Result<Unit>> {
                                runCatching {
                                    work {
                                        order(id)
                                        both.await(WAIT, TimeUnit.SECONDS)
                                        em.persist(line(id, n))
                                    }
                                }
                            }
                        }.map { it.get(WAIT, TimeUnit.SECONDS) }
                assertEquals(1, results.count { it.isSuccess })
                val failure = results.single { it.isFailure }.exceptionOrNull()
                assertTrue(failure is ConcurrencyConflictException, "$failure")
                assertEquals(2, rows())
            } finally {
                pool.shutdownNow()
            }
        }

        @Test
        fun `lines are seen only where their record is`() {
            val id = create(2)

            fun seen(
                scope: RecordScope,
                inTenant: UUID = tenant,
            ) = within(scope, inTenant) { unitOfWork.run { RecordLineQueries.visible(em, ContractOrderLine::class.java).size } }

            assertEquals(2, seen(ann))
            assertEquals(2, seen(reader))
            assertEquals(0, seen(bob))
            assertEquals(0, seen(ann, ids.next()))
            assertFailsWith<PlatformException> {
                work(reader) {
                    order(id)
                    em.persist(line(id, 2))
                }
            }
            assertEquals(2, rows())
        }

        @Test
        fun `a plain query and a find of a line show only what the record shows`() {
            val id = create(2)
            val gone = create(1)
            work { em.remove(order(gone)) }
            val first = work { lines(id).first().id }

            fun plain(
                scope: RecordScope,
                inTenant: UUID = tenant,
            ) = within(scope, inTenant) {
                unitOfWork.run {
                    val all = em.createQuery("select l from ContractOrderLine l", ContractOrderLine::class.java).resultList.size
                    val count = em.createQuery("select count(l) from ContractOrderLine l", Long::class.javaObjectType).singleResult
                    assertEquals(all.toLong(), count)
                    all to (em.find(ContractOrderLine::class.java, first) != null)
                }
            }

            assertEquals(2 to true, plain(ann), "the lines of the deleted record are not among them")
            assertEquals(2 to true, plain(reader))
            assertEquals(0 to false, plain(bob), "the lines of a record that the caller may not see")
            assertEquals(0 to false, plain(ann, ids.next()))
            val including =
                work {
                    SoftDeleteViews.including(em) {
                        em.createQuery("select l from ContractOrderLine l", ContractOrderLine::class.java).resultList.size
                    }
                }
            assertEquals(3, including, "the view that includes deleted records includes their lines")
        }

        @Test
        fun `a soft delete keeps the lines, hidden until the restore, and a purge takes them`() {
            val id = create(2)
            work { em.remove(order(id)) }
            assertEquals(2, rows())
            assertEquals(0, work { RecordLineQueries.visible(em, ContractOrderLine::class.java).size })
            val atOnce =
                within {
                    unitOfWork.run {
                        operations.restore(orders, id, it)
                        em.createQuery("select l from ContractOrderLine l", ContractOrderLine::class.java).resultList.size
                    }
                }
            assertEquals(2, atOnce, "the lines are back in the unit of work that restores")
            assertEquals(2, work { RecordLineQueries.visible(em, ContractOrderLine::class.java).size })
            work { em.remove(order(id)) }
            within { unitOfWork.run { operations.purge(orders, id, it) } }
            assertEquals(0, rows())
            assertEquals(0, jdbc.queryForObject("select count(*) from contract_order", Int::class.java))
        }

        @Test
        fun `a record that goes for good after a change of its lines takes all of them`() {
            val id = create(2)
            work {
                val order = order(id)
                em.persist(line(id, 2))
                em.flush()
                com.eolentislabs.eolent.data.SoftDeletePurge
                    .purging { em.remove(order) }
            }
            assertEquals(0, rows())
        }

        companion object {
            private const val WAIT = 30L

            @DynamicPropertySource
            @JvmStatic
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
