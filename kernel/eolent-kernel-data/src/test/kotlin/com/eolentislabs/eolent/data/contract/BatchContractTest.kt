package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.OutboxSignal
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.BatchRollback
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.persistence.UnitOfWorkBatch
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shared data contract of a batch (hub spec/import.md): many ordinary units of work in one transaction that keeps
 * all of them or none. A batch that is not kept leaves no record and no event and uses up no number.
 */
@SpringBootTest(classes = [ContractApp::class])
class BatchContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val sequences: SequenceAdmin,
        private val idempotency: IdempotencyStore,
        private val signal: OutboxSignal,
        private val em: EntityManager,
        private val tx: TransactionTemplate,
        private val jdbc: JdbcTemplate,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenant = ids.next()
        private val series = "contract.batch:2026"

        @BeforeEach
        fun clear() {
            for (table in TABLES) jdbc.update("delete from $table")
            inTenant { sequences.ensure(series) }
            signal.await(0)
        }

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(tenant, block)

        private fun counts(): Map<String, Int> = TABLES.associateWith { jdbc.queryForObject("select count(*) from $it", Int::class.java)!! }

        private fun note(code: String) = ContractNote(ids.next(), "title", code, Instant.now())

        // What an ordinary create does: a record, a numbered record, an event, plain JDBC, all in one unit of work.
        private fun create(code: String): UUID =
            unitOfWork.run { outbox ->
                val note = note(code).also(em::persist)
                em.persist(ContractInvoice(ids.next(), series).numbered())
                jdbc.update("insert into contract_label (id, name) values (?, ?)", ContractDatabase.bind(ids.next()), code)
                outbox.publish(ContractApp.NOTE_CREATED, mapOf("id" to note.id.toString()), note.id.toString())
                note.id
            }

        private fun <T> batch(
            keep: Boolean,
            work: (UnitOfWorkBatch) -> T,
        ): T = inTenant { unitOfWork.runBatch({ keep }, work) }

        private fun numbers(): List<String> =
            jdbc.queryForList("select number from contract_invoice order by number", String::class.java).filterNotNull()

        private fun next(): String? =
            inTenant { unitOfWork.run { ContractInvoice(ids.next(), series).numbered().also(em::persist) }.number }

        @Test
        fun `a batch that is not kept leaves nothing and uses up no number`() {
            assertEquals("INV-1", next())
            val before = counts()
            var undone = 0
            batch(keep = false) { batch ->
                repeat(5) { i ->
                    batch.item {
                        // A series that the batch itself creates, next to one that exists.
                        sequences.ensure("fresh", 100)
                        BatchRollback.register { undone++ }
                        create("c$i")
                    }
                }
            }
            assertEquals(before, counts())
            assertEquals(5, undone)
            assertFalse(signal.await(0))
            assertEquals("INV-2", next())
            assertNull(inTenant { sequences.last("fresh") })
        }

        @Test
        fun `a kept batch commits every item and wakes the dispatcher only after it`() {
            batch(keep = true) { batch ->
                repeat(3) { i -> batch.item { create("k$i") } }
                assertFalse(signal.await(0))
                assertEquals(0, onOtherThread { counts().getValue("contract_note") })
            }
            assertTrue(signal.await(0))
            assertEquals(3, counts().getValue("contract_note"))
            assertEquals(3, counts().getValue("contract_label"))
            assertEquals(3, counts().getValue("eolent_outbox"))
            assertEquals(listOf("INV-1", "INV-2", "INV-3"), numbers())
        }

        private fun <T> onOtherThread(block: () -> T): T =
            Executors.newVirtualThreadPerTaskExecutor().use { it.submit<T> { block() }.get(1, TimeUnit.MINUTES) }

        @Test
        fun `a unique rule broken by an item fails that item alone and takes no number`() {
            inTenant { create("taken") }
            val failed = mutableListOf<Int>()
            val codes = listOf("new", "taken", "twice", "twice", "last")
            batch(keep = true) { batch ->
                codes.forEachIndexed { i, code ->
                    try {
                        batch.item { create(code) }
                    } catch (expected: UniqueViolationException) {
                        failed += i
                    }
                }
            }
            assertEquals(listOf(1, 3), failed)
            assertEquals(4, counts().getValue("contract_note"))
            assertEquals(listOf("INV-1", "INV-2", "INV-3", "INV-4"), numbers())
        }

        @Test
        fun `a use case that repeats after a unique violation works inside an item`() {
            inTenant { create("taken") }
            batch(keep = true) { batch ->
                batch.item {
                    try {
                        create("taken")
                    } catch (expected: UniqueViolationException) {
                        create("other")
                    }
                }
            }
            assertEquals(2, counts().getValue("contract_note"))
            assertEquals(listOf("INV-1", "INV-2"), numbers())
        }

        @Test
        fun `a read of an item sees the items before it and nothing an item loaded stays for the next`() {
            batch(keep = true) { batch ->
                val first = batch.item { create("a") }
                batch.item {
                    val found = em.find(ContractNote::class.java, first)
                    assertEquals("a", found.code)
                    // Changed outside a unit of work and then failed: the next item must not see it.
                }
                assertFailsWith<IllegalStateException> {
                    batch.item {
                        unitOfWork.run {
                            em.find(ContractNote::class.java, first).title = "of a failed item"
                            em.flush()
                            error("the item fails")
                        }
                    }
                }
                batch.item { assertEquals("title", em.find(ContractNote::class.java, first).title) }
            }
            assertEquals("title", jdbc.queryForObject("select title from contract_note", String::class.java))
        }

        @Test
        fun `a batch that fails at its end commits nothing`() {
            val before = counts()
            assertFailsWith<IllegalStateException> {
                batch(keep = true) { batch ->
                    batch.item { create("a") }
                    error("the end fails")
                }
            }
            assertEquals(before, counts())
            assertEquals("INV-1", next())
        }

        @Test
        fun `a serializable and a conflict retrying unit of work run inside a batch`() {
            val levels = mutableListOf<String>()
            batch(keep = true) { batch ->
                batch.item {
                    unitOfWork.runSerializable {
                        levels += isolation()
                        em.persist(note("s"))
                    }
                }
                batch.item { unitOfWork.runRetryingConflicts { em.persist(note("r")) } }
            }
            assertEquals(2, counts().getValue("contract_note"))
            assertEquals("serializable", levels.last())
        }

        private fun quietly(work: () -> Unit) {
            try {
                work()
            } catch (expected: RuntimeException) {
                // The application swallowed it.
            }
        }

        private fun isolation(): String =
            jdbc
                .queryForObject(
                    if (ContractDatabase.isMySql) "select @@transaction_isolation" else "select current_setting('transaction_isolation')",
                    String::class.java,
                )!!
                .lowercase()

        @Test
        fun `a transaction that the database lost repeats the whole batch and is never an error of an item`() {
            val attempts = AtomicInteger()
            val failed = AtomicInteger()
            batch(keep = true) { batch ->
                val attempt = attempts.incrementAndGet()
                listOf("a", "b").forEach { code ->
                    try {
                        batch.item {
                            create(code)
                            if (attempt == 1 && code == "b") throw IllegalStateException(SQLException("lost", "40001"))
                        }
                    } catch (expected: IllegalStateException) {
                        failed.incrementAndGet()
                    }
                }
            }
            assertEquals(2, attempts.get())
            assertEquals(2, counts().getValue("contract_note"))
            assertEquals(listOf("INV-1", "INV-2"), numbers())
        }

        @Test
        fun `a transaction that ended under the batch is never committed in part`() {
            val attempts = AtomicInteger()
            val failure =
                assertFailsWith<PlatformException> {
                    batch(keep = true) { batch ->
                        attempts.incrementAndGet()
                        batch.item { create("a") }
                        // What a deadlock does on MySQL: the whole transaction is gone and the next statement starts another.
                        quietly { batch.item { jdbc.execute("rollback") } }
                        quietly { batch.item { create("b") } }
                    }
                }
            assertEquals(PlatformErrors.UNAVAILABLE, failure.type)
            assertTrue(attempts.get() > 1, "the batch was repeated")
            assertEquals(0, counts().getValue("contract_note"))
        }

        @Test
        fun `a real deadlock with another writer keeps every item once`() {
            val (first, second) = inTenant { create("x") to create("y") }
            val batchHasFirst = CountDownLatch(1)
            val otherHasSecond = CountDownLatch(1)
            val attempts = AtomicInteger()

            fun change(
                id: UUID,
                title: String,
            ) = em
                .createQuery("update ContractNote n set n.title = :title where n.id = :id")
                .setParameter("title", title)
                .setParameter("id", id)
                .executeUpdate()
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                val other =
                    pool.submit {
                        inTenant {
                            tx.executeWithoutResult {
                                batchHasFirst.await(1, TimeUnit.MINUTES)
                                // The heavier transaction, so that MySQL ends the batch and not this one.
                                repeat(50) { em.persist(note("heavy$it")) }
                                em.flush()
                                change(second, "other")
                                otherHasSecond.countDown()
                                // The batch waits first, so that PostgreSQL finds the deadlock on the batch's side.
                                Thread.sleep(500)
                                change(first, "other")
                            }
                        }
                    }
                val batched =
                    runCatching {
                        batch(keep = true) { batch ->
                            attempts.incrementAndGet()
                            batch.item {
                                unitOfWork.run {
                                    change(first, "batch")
                                    em.persist(note("from-batch"))
                                }
                            }
                            batchHasFirst.countDown()
                            otherHasSecond.await(1, TimeUnit.MINUTES)
                            batch.item { unitOfWork.run { change(second, "batch") } }
                        }
                    }
                val others = runCatching { other.get(2, TimeUnit.MINUTES) }
                // The database ended the batch once: it repeated itself and kept every item once.
                assertTrue(batched.isSuccess, batched.exceptionOrNull()?.stackTraceToString())
                assertTrue(others.isSuccess, others.exceptionOrNull()?.stackTraceToString())
                assertEquals(2, attempts.get())
                assertEquals(53, counts().getValue("contract_note"))
            }
        }

        @Test
        fun `a commit that the database refuses for certain undoes what the attempt did outside the database`() {
            // MySQL locks what a serializable transaction reads, so it never refuses the commit itself.
            if (ContractDatabase.isMySql) return
            inTenant { listOf("x", "y").forEach { create(it) } }

            fun titleFrom(
                read: String,
                write: String,
            ) {
                jdbc.queryForObject("select title from contract_note where code = ?", String::class.java, read)
                jdbc.update("update contract_note set title = 'changed' where code = ?", write)
            }
            val undone = mutableListOf<Int>()
            var attempt = 0
            var overtaken = false
            batch(keep = true) { batch ->
                val number = ++attempt
                batch.item { unitOfWork.runSerializable { titleFrom("x", "y") } }
                BatchRollback.register { undone += number }
                if (!overtaken) {
                    overtaken = true
                    // Each reads what the other writes, and the other commits first: the commit of the batch is refused.
                    onOtherThread { inTenant { unitOfWork.runSerializable { titleFrom("y", "x") } } }
                }
            }
            // The first attempt only asked for a serializable transaction; the second was refused at its commit; the third is kept.
            assertEquals(3, attempt)
            assertEquals(listOf(2), undone)
        }

        @Test
        fun `the claim of an idempotency key is saved only with what the batch keeps`() {
            idempotency.claim("jana", "key-1", "hash")
            batch(keep = false) { batch -> batch.item { create("a") } }
            assertNull(idempotency.find("jana", "key-1"))

            // The claim is still there for the commit after the batch, so the answer of a request that kept nothing is stored.
            inTenant { unitOfWork.run { } }
            assertTrue(idempotency.find("jana", "key-1") != null)

            idempotency.claim("jana", "key-2", "hash")
            batch(keep = true) { batch ->
                batch.item { create("b") }
                // A failing item does not take the claim of the request with it.
                assertFailsWith<UniqueViolationException> { batch.item { create("b") } }
                assertNull(idempotency.find("jana", "key-2"))
                unitOfWork.run { }
            }
            assertTrue(idempotency.find("jana", "key-2") != null)
        }

        @Test
        fun `a batch does not run inside another transaction, and a unit of work not inside another`() {
            assertFailsWith<IllegalStateException> { inTenant { unitOfWork.run { unitOfWork.runBatch<Unit>({ true }) { } } } }
            assertFailsWith<IllegalStateException> { batch(keep = true) { unitOfWork.runBatch<Unit>({ true }) { } } }
            assertFailsWith<IllegalStateException> { batch(keep = true) { it.item { unitOfWork.run { unitOfWork.run { } } } } }
        }

        @Test
        fun `a constraint that the database checks at commit fails its item`() {
            if (ContractDatabase.isMySql) return
            jdbc.execute("create table if not exists contract_deferred (code varchar(20) unique deferrable initially deferred)")
            jdbc.update("delete from contract_deferred")
            batch(keep = true) { batch ->
                batch.item { unitOfWork.run { jdbc.update("insert into contract_deferred values ('a')") } }
                assertFailsWith<UniqueViolationException> {
                    batch.item { unitOfWork.run { jdbc.update("insert into contract_deferred values ('a')") } }
                }
            }
            assertEquals(1, jdbc.queryForObject("select count(*) from contract_deferred", Int::class.java))
        }

        @Test
        fun `a constraint that is not deferred from the start stays checked by each statement`() {
            if (ContractDatabase.isMySql) return
            jdbc.execute("create table if not exists contract_immediate (code varchar(20) unique deferrable initially immediate)")
            jdbc.update("delete from contract_immediate")
            batch(keep = true) { batch ->
                batch.item { unitOfWork.run { jdbc.update("insert into contract_immediate values ('a')") } }
                var after = false
                assertFailsWith<UniqueViolationException> {
                    batch.item {
                        unitOfWork.run {
                            jdbc.update("insert into contract_immediate values ('a')")
                            after = true
                        }
                    }
                }
                assertFalse(after, "the statement itself was refused")
            }
        }

        companion object {
            private val TABLES = listOf("contract_note", "contract_label", "contract_invoice", "eolent_sequence", "eolent_outbox")

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
