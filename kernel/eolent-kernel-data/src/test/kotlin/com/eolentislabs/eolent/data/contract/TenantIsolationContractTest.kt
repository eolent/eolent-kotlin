package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException
import jakarta.persistence.EntityManager
import org.hibernate.PropertyValueException
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shared data contract of tenant isolation (hub spec/tenancy.md section 4): every database of the CI matrix runs it.
 */
@SpringBootTest(classes = [ContractApp::class])
class TenantIsolationContractTest
    @Autowired
    constructor(
        private val em: EntityManager,
        private val tx: TransactionTemplate,
        private val jdbc: JdbcTemplate,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenantA = ids.next()
        private val tenantB = ids.next()

        @BeforeEach
        fun clear() {
            jdbc.update("delete from contract_note")
            jdbc.update("delete from contract_label")
            jdbc.update("delete from contract_counter")
            jdbc.update("delete from contract_invoice")
            jdbc.update("delete from eolent_outbox")
            StatementCapture.statements.clear()
        }

        private fun note(code: String = "C-" + UUID.randomUUID().toString().take(8)) =
            ContractNote(ids.next(), "title", code, Instant.now())

        private fun create(
            tenant: UUID,
            code: String = "C-" + UUID.randomUUID().toString().take(8),
        ): UUID = TenantContext.inTenant(tenant) { tx.execute { note(code).also(em::persist).id } }

        private fun rows(where: String = "1 = 1"): Int =
            jdbc.queryForObject("select count(*) from contract_note where $where", Int::class.java)!!

        private fun assertTenantRequired(block: () -> Unit) {
            val failure = runCatching(block).exceptionOrNull()
            assertNotNull(failure, "expected a failure for lack of a tenant")
            assertTrue(generateSequence(failure) { it.cause }.any { it is TenantRequiredException }, "not TenantRequired: $failure")
        }

        @Test
        fun `a tenant-scoped entity gets a lazy proxy, which still reads in its tenant only`() {
            val id = TenantContext.inTenant(tenantA) { tx.execute { ContractCounter(ids.next(), 3).also(em::persist).id } }
            val hits =
                TenantContext.inTenant(tenantA) {
                    tx.execute {
                        val reference = em.getReference(ContractCounter::class.java, id)
                        // A final getter of the base class used to stop Hibernate from making proxies (HHH000305).
                        assertTrue(reference is org.hibernate.proxy.HibernateProxy, "no lazy proxy: ${reference::class}")
                        reference.hits
                    }
                }
            assertEquals(3, hits)
            val other =
                runCatching {
                    TenantContext.inTenant(tenantB) { tx.execute { em.getReference(ContractCounter::class.java, id).hits } }
                }.exceptionOrNull()
            assertTrue(
                other is jakarta.persistence.EntityNotFoundException || other?.cause is jakarta.persistence.EntityNotFoundException,
                "$other",
            )
        }

        @Test
        fun `a new row gets the tenant of the scope`() {
            val id = create(tenantA)
            assertEquals(
                1,
                jdbc.queryForObject(
                    "select count(*) from contract_note where id = ? and tenant_id = ?",
                    Int::class.java,
                    ContractDatabase.bind(id),
                    ContractDatabase.bind(tenantA),
                ),
            )
        }

        @Test
        fun `another tenant cannot find, list or count the row`() {
            val id = create(tenantA)
            TenantContext.inTenant(tenantB) {
                tx.execute {
                    assertNull(em.find(ContractNote::class.java, id), "em.find")
                    assertEquals(0, em.createQuery("select n from ContractNote n", ContractNote::class.java).resultList.size, "list")
                    assertEquals(
                        0L,
                        em.createQuery("select count(n) from ContractNote n", Long::class.javaObjectType).singleResult,
                        "count",
                    )
                }
            }
            TenantContext.inTenant(tenantA) { tx.execute { assertNotNull(em.find(ContractNote::class.java, id)) } }
        }

        @Test
        fun `the UPDATE and DELETE of a change name the tenant and the version`() {
            val id = create(tenantA)
            StatementCapture.statements.clear()
            TenantContext.inTenant(tenantA) {
                tx.execute { em.find(ContractNote::class.java, id).title = "changed" }
                tx.execute { em.remove(em.find(ContractNote::class.java, id)) }
            }
            val changes = StatementCapture.statements.filter { it.trimStart().startsWith("update") || it.trimStart().startsWith("delete") }
            assertEquals(2, changes.size, "captured: ${StatementCapture.statements}")
            changes.forEach { assertTrue(it.contains("tenant_id") && it.contains("version"), "tenant or version missing in: $it") }
            assertEquals(0, rows())
        }

        @Test
        fun `JPQL bulk statements are confined to the tenant`() {
            create(tenantA)
            TenantContext.inTenant(tenantB) {
                assertEquals(0, tx.execute { em.createQuery("update ContractNote n set n.title = 'x'").executeUpdate() })
                assertEquals(0, tx.execute { em.createQuery("delete from ContractNote n").executeUpdate() })
            }
            assertEquals(1, rows("title = 'title'"))
        }

        @Test
        fun `native SQL is not confined - it adds the tenant itself`() {
            create(tenantA)
            val seen =
                TenantContext.inTenant(tenantB) {
                    tx.execute { (em.createNativeQuery("select count(*) from contract_note").singleResult as Number).toInt() }
                }
            assertEquals(1, seen)
        }

        @Test
        fun `with no tenant, reading or writing tenant-scoped data fails instead of crossing tenants`() {
            val id = create(tenantA)
            assertTenantRequired { tx.execute { em.find(ContractNote::class.java, id) } }
            assertTenantRequired { tx.execute { em.createQuery("select n from ContractNote n", ContractNote::class.java).resultList } }
            assertTenantRequired { tx.execute { em.createQuery("update ContractNote n set n.title = 'x'").executeUpdate() } }
            assertTenantRequired { tx.execute { em.createQuery("delete from ContractNote n").executeUpdate() } }
            assertTenantRequired { tx.execute { em.persist(note()) } }
            assertEquals(1, rows("title = 'title'"))
        }

        @Test
        fun `a transaction begun with no tenant stays without one inside a tenant scope`() {
            // Hibernate takes the tenant when the session opens; a scope entered later does not reach it.
            assertTenantRequired { tx.execute { TenantContext.inTenant(tenantA) { em.persist(note()) } } }
            assertEquals(0, rows())
        }

        // Hibernate's own tenant check refuses the row before any SQL is sent, so no other failure (a primary key that
        // collides, a constraint) can stand in for it.
        private fun assertForeignTenantRefused(block: () -> Unit) {
            StatementCapture.statements.clear()
            val failure = runCatching(block).exceptionOrNull()
            assertNotNull(failure, "expected the tenant check to refuse the row")
            val check = generateSequence(failure) { it.cause }.filterIsInstance<PropertyValueException>().firstOrNull()
            assertNotNull(check, "not Hibernate's tenant check: $failure")
            assertTrue(check.message.orEmpty().contains("tenant id differs from current tenant id"), check.message)
            assertTrue(StatementCapture.statements.none { it.trimStart().startsWith("insert") }, "an insert was sent")
        }

        @Test
        fun `a row cannot be created for another tenant`() {
            assertForeignTenantRefused { TenantContext.inTenant(tenantA) { tx.execute { em.persist(note().claimTenant(tenantB)) } } }
            assertEquals(0, rows())
        }

        @Test
        fun `merging another tenant's detached row is refused and leaves the row as it was`() {
            val id = create(tenantA)
            val detached = TenantContext.inTenant(tenantA) { tx.execute { em.find(ContractNote::class.java, id) }!! }
            detached.title = "stolen"
            assertForeignTenantRefused { TenantContext.inTenant(tenantB) { tx.execute { em.merge(detached) } } }
            assertEquals(
                1,
                jdbc.queryForObject(
                    "select count(*) from contract_note where id = ? and tenant_id = ? and title = 'title'",
                    Int::class.java,
                    ContractDatabase.bind(id),
                    ContractDatabase.bind(tenantA),
                ),
            )
            assertEquals(1, rows())
        }

        @Test
        fun `an entity that is not tenant-scoped needs no tenant`() {
            val id = ids.next()
            tx.execute { em.persist(ContractLabel(id, "label")) }
            assertEquals("label", tx.execute { em.find(ContractLabel::class.java, id).name })
        }

        @Test
        fun `a value is unique within a tenant, and the violation names the constraint`() {
            create(tenantA, "SAME")
            create(tenantB, "SAME")
            val failure = assertFailsWith<RuntimeException> { create(tenantA, "SAME") }
            val violation = UniqueViolations.read(failure)
            assertNotNull(violation, "not read as a unique violation: $failure")
            assertEquals("uq_contract_note_tenant_code", violation.constraintName)
            assertNull(UniqueViolations.read(IllegalStateException("other")))
        }

        @Test
        fun `instants keep microseconds in UTC past 2038, and UUIDv7 ids keep their order`() {
            val at = Instant.parse("2040-02-29T23:59:59.123456Z")
            val ordered =
                (1..5).map {
                    UuidV7Generator(
                        Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L + it), java.time.ZoneOffset.UTC),
                    ).next()
                }
            TenantContext.inTenant(tenantA) {
                tx.execute { ordered.forEach { em.persist(ContractNote(it, "t", it.toString().take(20), at)) } }
                tx.execute {
                    assertEquals(at, em.find(ContractNote::class.java, ordered[0]).createdAt.truncatedTo(ChronoUnit.MICROS))
                    assertEquals(ordered, em.createQuery("select n.id from ContractNote n order by n.id", UUID::class.java).resultList)
                }
            }
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
