package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Clock
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The shared data contract of gap-free numbering: a number is taken in the transaction of the save, never lost. */
@SpringBootTest(classes = [ContractApp::class])
class NumberingContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val sequences: SequenceAdmin,
        private val em: EntityManager,
        private val jdbc: JdbcTemplate,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenant = ids.next()
        private val series = "contract.invoice:2026"

        @BeforeEach
        fun clear() {
            for (table in listOf("contract_invoice", "eolent_sequence", "eolent_outbox")) jdbc.update("delete from $table")
        }

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(tenant, block)

        private fun save(series: String = this.series): String? =
            inTenant { unitOfWork.run { ContractInvoice(ids.next(), series).numbered().also(em::persist) }.number }

        private fun numbers(): List<String?> = jdbc.queryForList("select number from contract_invoice order by number", String::class.java)

        @Test
        fun `a saved entity gets the next number of its series`() {
            inTenant { sequences.ensure(series, 100) }
            assertNull(inTenant { sequences.last(series) })
            assertEquals("INV-100", save())
            assertEquals("INV-101", save())
            assertEquals(101L, inTenant { sequences.last(series) })
        }

        @Test
        fun `a numbered entity loaded and saved again keeps its number and takes no other`() {
            inTenant { sequences.ensure(series) }
            val id = ids.next()
            inTenant { unitOfWork.run { em.persist(ContractInvoice(id, series).numbered()) } }
            inTenant { unitOfWork.run { em.find(ContractInvoice::class.java, id).series = series } }
            inTenant { unitOfWork.run { em.find(ContractInvoice::class.java, id) } }
            assertEquals(listOf<String?>("INV-1"), numbers())
            assertEquals(1L, inTenant { sequences.last(series) })
        }

        @Test
        fun `ensuring a series again changes nothing`() {
            inTenant { sequences.ensure(series) }
            save()
            inTenant { sequences.ensure(series, 50) }
            assertEquals("INV-2", save())
        }

        @Test
        fun `a save that fails does not use up its number`() {
            inTenant { sequences.ensure(series) }
            val failure =
                assertFailsWith<IllegalStateException> {
                    inTenant {
                        unitOfWork.run {
                            em.persist(ContractInvoice(ids.next(), series))
                            error("the use case failed")
                        }
                    }
                }
            assertEquals("the use case failed", failure.message)
            assertEquals("INV-1", save())
        }

        @Test
        fun `a series that was never created is an error, and nothing is saved`() {
            val failure = assertFailsWith<IllegalStateException> { save("contract.invoice:never") }
            assertTrue(failure.message.orEmpty().contains("does not exist"), failure.message)
            assertEquals(0, numbers().size)
        }

        @Test
        fun `each tenant has its own series`() {
            inTenant { sequences.ensure(series) }
            val other = ids.next()
            TenantContext.inTenant(other) { sequences.ensure(series) }
            save()
            save()
            assertEquals(
                "INV-1",
                TenantContext.inTenant(
                    other,
                ) { unitOfWork.run { ContractInvoice(ids.next(), series).numbered().also(em::persist) }.number },
            )
        }

        @Test
        fun `concurrent saves of one series get every number once, with no gap`() {
            inTenant { sequences.ensure(series) }
            val savers = 8
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                (1..savers).map { pool.submit { save() } }.forEach { it.get(2, TimeUnit.MINUTES) }
            }
            assertEquals((1..savers).map { "INV-$it" }.sorted(), numbers())
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
