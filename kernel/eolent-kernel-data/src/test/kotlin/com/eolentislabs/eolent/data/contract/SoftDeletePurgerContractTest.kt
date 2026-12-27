package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.SoftDeleteOperations
import com.eolentislabs.eolent.data.SoftDeletePurger
import com.eolentislabs.eolent.data.SoftDeleteRetention
import com.eolentislabs.eolent.data.SoftDeleteTarget
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** The purge of expired deleted rows (hub spec/soft-delete.md section 5): every database of the CI matrix runs it. */
@SpringBootTest(classes = [ContractApp::class])
class SoftDeletePurgerContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val em: EntityManager,
        private val emf: EntityManagerFactory,
        private val jdbc: JdbcTemplate,
        private val operations: SoftDeleteOperations,
        private val handler: NoteDeletions,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val a = ids.next()
        private val b = ids.next()
        private val docs = SoftDeleteTarget(ContractDoc::class.java, "contract", "Doc")

        @BeforeEach
        fun clear() {
            jdbc.update("delete from contract_doc")
            handler.seenDocs.clear()
        }

        private fun purger(days: Long) =
            SoftDeletePurger(listOf(docs), unitOfWork, emf, em, operations, { listOf(a, b) }, { days }, Clock.systemUTC())

        private fun deleted(
            tenant: UUID,
            code: String,
            daysAgo: Long,
        ): UUID {
            val id = ids.next()
            TenantContext.inTenant(tenant) { unitOfWork.run { em.persist(ContractDoc(id, code, "t")) } }
            TenantContext.inTenant(tenant) { unitOfWork.run { em.remove(em.find(ContractDoc::class.java, id)!!) } }
            val at = Instant.now().minus(daysAgo, ChronoUnit.DAYS)
            jdbc.update("update contract_doc set deleted_at = ? where id = ?", ContractDatabase.instant(at), ContractDatabase.bind(id))
            return id
        }

        private fun count() = jdbc.queryForObject("select count(*) from contract_doc", Int::class.java)

        @Test
        fun `only rows deleted longer ago than the period go, in every tenant, and live rows stay`() {
            val old1 = deleted(a, "o1", 31)
            val old2 = deleted(b, "o2", 40)
            deleted(a, "new", 29)
            TenantContext.inTenant(a) { unitOfWork.run { em.persist(ContractDoc(ids.next(), "live", "t")) } }
            val result = purger(30).purgeExpired()
            assertEquals(SoftDeletePurger.Result(2, 0), result)
            assertEquals(2, count())
            assertEquals(setOf(old1, old2), handler.seenDocs.toSet(), "the handlers ran for the purged rows only")
        }

        @Test
        fun `a long backlog goes in batches`() {
            repeat(SoftDeletePurger.BATCH + 20) { n ->
                jdbc.update(
                    "insert into contract_doc (id, tenant_id, code, title, version, is_deleted, deleted_at) values (?, ?, ?, 't', 0, ?, ?)",
                    ContractDatabase.bind(ids.next()),
                    ContractDatabase.bind(a),
                    "bulk$n",
                    true,
                    ContractDatabase.instant(Instant.now().minus(90, ChronoUnit.DAYS)),
                )
            }
            assertEquals(SoftDeletePurger.Result(SoftDeletePurger.BATCH + 20, 0), purger(30).purgeExpired())
            assertEquals(0, count())
        }

        @Test
        fun `a row whose purge fails is left and counted, the others of its batch go`() {
            deleted(a, NoteDeletions.POISON, 40)
            deleted(a, "fine1", 40)
            deleted(a, "fine2", 41)
            assertEquals(SoftDeletePurger.Result(2, 1), purger(30).purgeExpired())
            assertEquals(1, count())
        }

        @Test
        fun `a run cut short by too many stuck rows says that rows are left`() {
            deleted(a, NoteDeletions.POISON, 40)
            deleted(a, "behind", 20)
            val cut = SoftDeletePurger(listOf(docs), unitOfWork, emf, em, operations, { listOf(a) }, { 10 }, Clock.systemUTC(), 1, 1)
            assertEquals(SoftDeletePurger.Result(0, 2), cut.purgeExpired())
            assertEquals(2, count())
        }

        @Test
        fun `a period of zero purges everything deleted`() {
            deleted(a, "z", 0)
            assertEquals(1, purger(0).purgeExpired().purged)
        }

        @Test
        fun `the default retention is thirty days`() {
            assertEquals(30, SoftDeleteRetention.DEFAULT.days())
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
