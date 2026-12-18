package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.kernel.access.RecordScope
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The shared data contract of own records (hub spec/record-access.md): every database of the CI matrix runs it. */
@SpringBootTest(classes = [ContractApp::class])
class RecordAccessContractTest
    @Autowired
    constructor(
        private val em: EntityManager,
        private val tx: TransactionTemplate,
        private val jdbc: JdbcTemplate,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenant = ids.next()
        private val ann = RecordScope(ids.next(), setOf(ids.next()))
        private val bob = RecordScope(ids.next(), setOf(ids.next()))
        private val readAll = setOf("Contract.Memos.ReadAll", "Contract.Folders.ReadAll")
        private val head = RecordScope(ids.next(), emptySet(), readAll)
        private val boss = RecordScope(ids.next(), emptySet(), readAll + setOf("Contract.Memos.WriteAll", "Contract.Folders.WriteAll"))

        @BeforeEach
        fun clear() {
            jdbc.update("delete from contract_memo")
            jdbc.update("delete from contract_folder")
        }

        private fun <T> asScope(
            scope: RecordScope,
            block: () -> T,
        ): T? = TenantContext.inTenant(tenant) { RecordScopes.run(scope) { tx.execute { block().also { em.flush() } } } }

        private fun memo(
            scope: RecordScope,
            title: String,
        ): UUID = asScope(scope) { ContractMemo(ids.next(), title).also(em::persist).id }!!

        private fun titles(scope: RecordScope): List<String> =
            asScope(scope) { em.createQuery("select m.title from ContractMemo m order by m.title", String::class.java).resultList }!!

        @Test
        fun `a person sees only their own rows`() {
            memo(ann, "a1")
            memo(bob, "b1")
            assertEquals(listOf("a1"), titles(ann))
            assertEquals(listOf("b1"), titles(bob))
        }

        @Test
        fun `readAll sees every row, and a row of nobody only to readAll`() {
            memo(ann, "a1")
            memo(bob, "b1")
            jdbc.update("update contract_memo set owner_user_id = null where title = 'b1'")
            assertEquals(listOf("a1", "b1"), titles(head))
            assertEquals(listOf("a1"), titles(ann))
            assertEquals(emptyList(), titles(bob))
        }

        @Test
        fun `with no scope an owned entity matches nothing, and the system sees all`() {
            memo(ann, "a1")
            val none = TenantContext.inTenant(tenant) { tx.execute { em.createQuery("select m from ContractMemo m").resultList }!! }
            assertEquals(0, none.size)
            val all =
                TenantContext.inTenant(tenant) {
                    RecordScopes.runAsSystem { tx.execute { em.createQuery("select m from ContractMemo m").resultList }!! }
                }
            assertEquals(1, all.size)
        }

        @Test
        fun `another person's row is not found by id`() {
            val id = memo(ann, "a1")
            assertNull(asScope(bob) { em.find(ContractMemo::class.java, id) })
            assertNotNull(asScope(ann) { em.find(ContractMemo::class.java, id) })
        }

        @Test
        fun `readAll without writeAll cannot change or delete another person's row`() {
            val id = memo(ann, "a1")
            assertFailsWith<PlatformException> { asScope(head) { em.find(ContractMemo::class.java, id)!!.title = "x" } }
            assertFailsWith<PlatformException> { asScope(head) { em.remove(em.find(ContractMemo::class.java, id)!!) } }
            asScope(boss) { em.find(ContractMemo::class.java, id)!!.title = "x" }
            assertEquals(listOf("x"), titles(ann))
        }

        @Test
        fun `a person cannot add a row for somebody else without writeAll`() {
            assertFailsWith<PlatformException> {
                asScope(ann) { ContractMemo(ids.next(), "m").also { it.ownerUserId = bob.userId }.also(em::persist) }
            }
            asScope(boss) { ContractMemo(ids.next(), "m").also { it.ownerUserId = bob.userId }.also(em::persist) }
            assertEquals(listOf("m"), titles(bob))
        }

        @Test
        fun `a department's rows are seen by its members only`() {
            val dep = ann.departmentIds.first()
            asScope(ann) { ContractFolder(ids.next(), "f").also { it.departmentId = dep }.also(em::persist) }
            val query = "select f.title from ContractFolder f"
            assertEquals(listOf("f"), asScope(ann) { em.createQuery(query, String::class.java).resultList })
            assertEquals(emptyList(), asScope(bob) { em.createQuery(query, String::class.java).resultList })
            assertEquals(listOf("f"), asScope(head) { em.createQuery(query, String::class.java).resultList })
            assertFailsWith<PlatformException> {
                asScope(bob) { ContractFolder(ids.next(), "g").also { it.departmentId = dep }.also(em::persist) }
            }
        }

        @Test
        fun `a row created in a transaction can be changed and deleted in it by its creator`() {
            asScope(ann) {
                val memo = ContractMemo(ids.next(), "m").also(em::persist)
                em.flush()
                memo.title = "changed"
                em.flush()
                em.remove(memo)
            }
            assertEquals(emptyList(), titles(ann))
            val dep = ann.departmentIds.first()
            asScope(ann) {
                val folder = ContractFolder(ids.next(), "f").also { it.departmentId = dep }.also(em::persist)
                em.flush()
                folder.title = "changed"
                em.flush()
                em.remove(folder)
            }
        }

        @Test
        fun `readAll without writeAll cannot change or delete a row of a department it is not in`() {
            val dep = ann.departmentIds.first()
            val id = asScope(ann) { ContractFolder(ids.next(), "f").also { it.departmentId = dep }.also(em::persist).id }!!
            assertFailsWith<PlatformException> { asScope(head) { em.find(ContractFolder::class.java, id)!!.title = "x" } }
            assertFailsWith<PlatformException> { asScope(head) { em.remove(em.find(ContractFolder::class.java, id)!!) } }
            asScope(ann) { em.find(ContractFolder::class.java, id)!!.title = "mine" }
            asScope(boss) { em.remove(em.find(ContractFolder::class.java, id)!!) }
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
