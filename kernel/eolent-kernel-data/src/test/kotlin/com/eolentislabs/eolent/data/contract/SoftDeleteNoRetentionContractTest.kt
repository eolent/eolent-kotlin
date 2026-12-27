package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.SoftDeleteRetention
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals

/** With a retention of `0` a delete removes the row at once: nothing is left to restore, and the handlers run. */
@SpringBootTest(classes = [ContractApp::class, NoRetention::class])
class SoftDeleteNoRetentionContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val em: EntityManager,
        private val jdbc: JdbcTemplate,
        private val handler: NoteDeletions,
    ) {
        @Test
        fun `a retention of zero turns a delete into a purge`() {
            val tenant = UuidV7Generator(Clock.systemUTC()).next()
            val id = UuidV7Generator(Clock.systemUTC()).next()
            jdbc.update("delete from contract_doc")
            TenantContext.inTenant(tenant) { unitOfWork.run { em.persist(ContractDoc(id, "zero", "t")) } }
            TenantContext.inTenant(tenant) { unitOfWork.run { em.remove(em.find(ContractDoc::class.java, id)!!) } }
            assertEquals(0, jdbc.queryForObject("select count(*) from contract_doc", Int::class.java))
            assertEquals(listOf(id), handler.seenDocs.filter { it == id })
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }

@org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
open class NoRetention {
    @Bean
    open fun zeroDays(): SoftDeleteRetention = SoftDeleteRetention { 0 }
}
