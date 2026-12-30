package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.data.contract.ContractApp
import com.eolentislabs.eolent.data.contract.ContractDatabase
import com.eolentislabs.eolent.data.contract.ContractItem
import com.eolentislabs.eolent.data.contract.ContractItemStock
import com.eolentislabs.eolent.data.contract.ShopModules
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.persistence.RowVersions
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.BoundTenantProvider
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BOUND = "aaaaaaaa-0000-4000-8000-000000000001"

/** The data layer over tables that another application made and writes (hub ADR 0018): every database of the CI matrix runs it. */
@SpringBootTest(classes = [ContractApp::class, ShopModules::class], properties = ["eolent.bound-tenants.shop=$BOUND"])
@ExtendWith(OutputCaptureExtension::class)
class ImportedTableContractTest
    @Autowired
    constructor(
        private val em: EntityManager,
        private val factory: EntityManagerFactory,
        private val tx: TransactionTemplate,
        private val dataSource: DataSource,
        private val provider: BoundTenantProvider,
        private val unitOfWork: UnitOfWork,
    ) {
        private val bound = UUID.fromString(BOUND)

        @BeforeEach
        fun clear() {
            elsewhere("delete from contract_item", "delete from contract_item_stock")
        }

        // What the other application does: statements on a connection of its own, committed at once.
        private fun elsewhere(vararg statements: String) {
            dataSource.connection.use { connection ->
                connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
            }
        }

        private fun byOwner(statement: String) {
            ContractDatabase.owner().use { connection -> connection.createStatement().use { it.execute(statement) } }
        }

        private fun <T> inBound(block: () -> T): T? = TenantContext.inTenant(bound) { tx.execute { block().also { em.flush() } } }

        private fun item(name: String): ContractItem = inBound { ContractItem(name).also(em::persist) }!!

        private fun refusal(work: () -> Unit): PlatformException =
            assertFailsWith<PlatformException> { TenantContext.inTenant(bound) { unitOfWork.run { work() } } }

        private fun names(): List<String> = inBound { em.createQuery("select i.name from ContractItem i", String::class.java).resultList }!!

        // A trigger of the other application that rejects a row named `bad`; [deferred] raises at the commit (PostgreSQL only).
        private fun <T> rejecting(
            event: String,
            deferred: Boolean = false,
            test: () -> T,
        ): T {
            if (ContractDatabase.isMySql) {
                byOwner(
                    "create trigger reject_bad before $event on contract_item for each row " +
                        "begin if new.name = 'bad' then signal sqlstate '45000' set message_text = 'bad is not a name'; end if; end",
                )
            } else {
                elsewhere(
                    "create or replace function reject_bad() returns trigger language plpgsql as " +
                        "'begin if new.name = ''bad'' then raise exception ''% is not a name'', new.name; end if; return new; end'",
                    if (deferred) {
                        "create constraint trigger reject_bad after $event on contract_item deferrable initially deferred " +
                            "for each row execute function reject_bad()"
                    } else {
                        "create trigger reject_bad before $event on contract_item for each row execute function reject_bad()"
                    },
                )
            }
            try {
                return test()
            } finally {
                byOwner(if (ContractDatabase.isMySql) "drop trigger reject_bad" else "drop trigger reject_bad on contract_item")
            }
        }

        @Test
        fun `a rule of the other application refuses a write as 409 and nothing is written`(output: CapturedOutput) {
            elsewhere("alter table contract_item add constraint contract_item_not_void check (name <> 'void')")
            try {
                val checked =
                    refusal {
                        em.persist(ContractItem("good"))
                        em.persist(ContractItem("void"))
                    }
                assertEquals(PlatformErrors.REFUSED_BY_DATABASE, checked.type)
                assertNull(checked.detail)
                assertEquals(emptyList(), names())
            } finally {
                elsewhere(
                    "alter table contract_item drop " +
                        (if (ContractDatabase.isMySql) "check" else "constraint") + " contract_item_not_void",
                )
            }
            rejecting("insert") {
                assertEquals(PlatformErrors.REFUSED_BY_DATABASE, refusal { em.persist(ContractItem("bad")) }.type)
            }
            val key = item("tea").key!!
            rejecting("update") {
                val changed = refusal { em.find(ContractItem::class.java, key).name = "bad" }
                assertEquals(PlatformErrors.REFUSED_BY_DATABASE, changed.type)
            }
            assertEquals(listOf("tea"), names())
            assertFalse("bad is not a name" in output.all, "the database's message is in the log")
            assertTrue("SQLSTATE" in output.all)
        }

        @Test
        fun `a deferred rule that refuses at the commit is a 409 too`() {
            if (ContractDatabase.isMySql) return
            rejecting("insert", deferred = true) {
                assertEquals(PlatformErrors.REFUSED_BY_DATABASE, refusal { em.persist(ContractItem("bad")) }.type)
            }
            assertEquals(emptyList(), names())
        }

        @Test
        fun `a refusal by a table of the application's own stays a fault`() {
            val failure =
                assertFails {
                    TenantContext.inTenant(bound) {
                        unitOfWork.run {
                            em.persist(ContractItem("tea"))
                            em.createNativeQuery("insert into eolent_outbox (id) values (null)").executeUpdate()
                        }
                    }
                }
            assertFalse(failure is PlatformException, failure.toString())
            assertEquals(emptyList(), names())
        }

        private fun rows(key: Int) = listOf(ImportedRow(ContractItem::class.java, key), ImportedRow(ContractItemStock::class.java, key))

        private fun versionOf(rows: List<Any?>): String =
            RowVersions.combine((rows[0] as ContractItem).rowVersion, (rows[1] as ContractItemStock?)?.rowVersion)

        private fun version(key: Int): String = inBound { versionOf(ImportedRows.lock(em, rows(key))) }!!

        @Test
        fun `the database gives the key and the identifier, and a row of the other application has one too`() {
            val item = item("tea")
            assertNotNull(item.key)
            assertNotNull(item.id)
            assertNotNull(item.rowVersion)
            elsewhere("insert into contract_item (name) values ('theirs')")
            val ids = inBound { em.createQuery("select i.id from ContractItem i", UUID::class.java).resultList }!!
            assertEquals(2, ids.filterNotNull().toSet().size)
        }

        @Test
        fun `the version follows every table of the record`() {
            val key = item("tea").key!!
            val alone = version(key)
            elsewhere("insert into contract_item_stock (item_id, amount) values ($key, 1)")
            val withPart = version(key)
            assertNotEquals(alone, withPart)
            elsewhere("update contract_item_stock set amount = 2")
            val changed = version(key)
            assertNotEquals(withPart, changed)
            assertEquals(changed, version(key))
        }

        @Test
        fun `the locked rows are as committed, and the other application waits until the transaction ends`() {
            val key = item("tea").key!!
            elsewhere("insert into contract_item_stock (item_id, amount) values ($key, 1)")
            val impatient =
                if (ContractDatabase.isMySql) "set session innodb_lock_wait_timeout = 1" else "set lock_timeout = '500ms'"
            inBound {
                // Read before the other application commits: under the lock the rows are read anew.
                assertEquals("tea", em.find(ContractItem::class.java, key).name)
                elsewhere("update contract_item set name = 'coffee'")
                val locked = ImportedRows.lock(em, rows(key))
                assertEquals("coffee", (locked[0] as ContractItem).name)
                assertFails { elsewhere(impatient, "update contract_item_stock set amount = 3") }
            }
            elsewhere("update contract_item_stock set amount = 3")
        }

        @Test
        fun `a missing part is null, and a lock needs a transaction`() {
            val key = item("tea").key!!
            assertNull(inBound { ImportedRows.lock(em, rows(key)) }!![1])
            assertFails { TenantContext.inTenant(bound) { ImportedRows.lock(em, rows(key)) } }
        }

        private fun ready(tenantExists: Boolean = true): Boolean {
            val directory =
                object : TenantDirectory {
                    override fun findById(id: UUID) = TenantInfo(id, "shop", TenantStatus.ACTIVE).takeIf { tenantExists }

                    override fun findBySlug(slug: String): TenantInfo? = null
                }
            val modules = ShopModules().shopModuleSet()
            return BoundTableReadiness({ modules }, provider, { directory }, { factory }).isReady()
        }

        @Test
        fun `the readiness check finds what is not as the classes say`() {
            assertTrue(ready())
            assertFalse(ready(tenantExists = false))
            elsewhere("alter table contract_item rename column name to title")
            assertFalse(ready())
            elsewhere("alter table contract_item rename column title to name", "alter table contract_item_stock rename to gone")
            assertFalse(ready())
            elsewhere("alter table gone rename to contract_item_stock", "insert into contract_item (name, eolent_id) values ('x', null)")
            assertFalse(ready())
            elsewhere("delete from contract_item", "alter table contract_item add extra integer")
            assertTrue(ready())
            elsewhere("alter table contract_item drop column extra")
        }

        @Test
        fun `an invalid index of PostgreSQL is not ready`() {
            if (ContractDatabase.isMySql) return
            elsewhere("insert into contract_item (name) values ('same'), ('same')")
            assertFails { elsewhere("create unique index concurrently contract_item_name on contract_item (name)") }
            assertFalse(ready())
            elsewhere("drop index contract_item_name")
            assertTrue(ready())
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
