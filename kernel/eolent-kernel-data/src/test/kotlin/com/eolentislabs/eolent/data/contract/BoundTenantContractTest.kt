package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.BoundFilters
import com.eolentislabs.eolent.data.BoundTenant
import com.eolentislabs.eolent.data.BoundTenantEntity
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.Filter
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BOUND = "aaaaaaaa-0000-4000-8000-000000000001"

@Entity
@Table(name = "contract_product")
@BoundTenant("shop")
@Filter(name = BoundFilters.TENANT, condition = "'shop' in (:modules)")
open class ContractProduct(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var name: String = "",
) : BoundTenantEntity()

/** A further table of the same record. */
@Entity
@Table(name = "contract_product_stock")
@BoundTenant("shop")
@Filter(name = BoundFilters.TENANT, condition = "'shop' in (:modules)")
open class ContractProductStock(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false) open var amount: Int = 0,
) : BoundTenantEntity()

/** The shared data contract of bound-tenant entities (hub spec/tenancy.md section 4): every database of the CI matrix runs it. */
@SpringBootTest(classes = [ContractApp::class, BoundTenantContractTest.Shop::class], properties = ["eolent.bound-tenants.shop=$BOUND"])
class BoundTenantContractTest
    @Autowired
    constructor(
        private val em: EntityManager,
        private val tx: TransactionTemplate,
        private val jdbc: JdbcTemplate,
    ) {
        @TestConfiguration(proxyBeanMethods = false)
        open class Shop {
            @Bean
            open fun shopModules(): ModuleSet =
                ModuleSet.of(
                    // With the contract's own module: the application's entities and soft-delete targets are its.
                    ContractApp.CONTRACT_MODULES.manifests +
                        ManifestReader.read(
                            """
                            { "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
                              "entities": [{ "name": "Product", "tenancy": "boundTenant" }] }
                            """,
                            "shop",
                        ),
                )
        }

        private val ids = UuidV7Generator(Clock.systemUTC())
        private val bound = UUID.fromString(BOUND)
        private val other = ids.next()

        @BeforeEach
        fun clear() {
            jdbc.update("delete from contract_product")
            jdbc.update("delete from contract_product_stock")
        }

        private fun <T> inTenant(
            tenant: UUID,
            block: () -> T,
        ): T? = TenantContext.inTenant(tenant) { tx.execute { block().also { em.flush() } } }

        private fun product(name: String): UUID = inTenant(bound) { ContractProduct(ids.next(), name).also(em::persist).id }!!

        private fun names(tenant: UUID): List<String> =
            inTenant(tenant) { em.createQuery("select p.name from ContractProduct p order by p.name", String::class.java).resultList }!!

        @Test
        fun `only the bound tenant sees the rows, and every other finds none`() {
            val id = product("tea")
            assertEquals(listOf("tea"), names(bound))
            assertEquals(emptyList(), names(other))
            assertNotNull(inTenant(bound) { em.find(ContractProduct::class.java, id) })
            assertNull(inTenant(other) { em.find(ContractProduct::class.java, id) })
            assertEquals(0, inTenant(other) { em.createQuery("update ContractProduct p set p.name = 'x'").executeUpdate() })
            assertEquals(0, inTenant(other) { em.createQuery("delete from ContractProduct p").executeUpdate() })
            assertEquals(listOf("tea"), names(bound))
        }

        @Test
        fun `another tenant cannot add, change or remove a row`() {
            val id = product("tea")
            assertFailsWith<PlatformException> { inTenant(other) { em.persist(ContractProduct(ids.next(), "theirs")) } }
            assertFailsWith<PlatformException> { inTenant(other) { em.persist(ContractProductStock(ids.next(), 1)) } }
            // A row loaded in the bound tenant and written when the tenant is another one.
            assertFailsWith<PlatformException> {
                tx.execute {
                    val row = TenantContext.inTenant(bound) { em.find(ContractProduct::class.java, id) }!!
                    TenantContext.inTenant(other) {
                        row.name = "theirs"
                        em.flush()
                    }
                }
            }
            assertFailsWith<PlatformException> {
                tx.execute {
                    val row = TenantContext.inTenant(bound) { em.find(ContractProduct::class.java, id) }!!
                    TenantContext.inTenant(other) { em.remove(row) }
                }
            }
            assertEquals(listOf("tea"), names(bound))
        }

        @Test
        fun `with no tenant the rows are an error, and other entities are not touched`() {
            product("tea")
            val refused = assertFails { tx.execute { em.createQuery("select p from ContractProduct p").resultList } }
            assertTrue(generateSequence(refused) { it.cause }.any { it is TenantRequiredException }, refused.toString())
            assertEquals(0, tx.execute { em.createQuery("select l from ContractLabel l where l.name = 'none'").resultList }!!.size)
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
