package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.CatalogUniqueRules
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.persistence.UniqueRules
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenancyMode
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Clock
import java.time.Instant
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * What the data layer knows of a unique violation no module answers (hub spec/error-format.md section 4a), on every
 * database of the CI matrix: the properties of the rule, and whether it speaks of another tenant.
 */
@SpringBootTest(classes = [ContractApp::class])
@ExtendWith(OutputCaptureExtension::class)
class UniqueRulesContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val em: EntityManager,
        private val factory: EntityManagerFactory,
        private val dataSource: DataSource,
        private val jdbc: JdbcTemplate,
        private val rules: UniqueRules,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())

        @BeforeEach
        @AfterEach
        fun clear() {
            jdbc.update("delete from contract_note")
            jdbc.update("delete from contract_label")
        }

        private fun note(
            code: String,
            title: String = "title",
        ) = ContractNote(ids.next(), title, code, Instant.now())

        private fun refused(block: () -> Unit): UniqueViolationException =
            assertFailsWith<UniqueViolationException> { TenantContext.inTenant(ids.next()) { unitOfWork.run { block() } } }

        @Test
        fun `a rule with the tenant names its other properties`() {
            val violation =
                refused {
                    em.persist(note("SAME"))
                    em.persist(note("SAME"))
                }
            assertEquals("uq_contract_note_tenant_code", violation.constraintName)
            assertEquals("contract_note", violation.tableName)
            val rule = rules.ruleOf(violation)!!
            assertEquals(listOf("code"), rule.properties)
            assertFalse(rule.acrossTenants)
        }

        @Test
        fun `a rule of tenant data without the tenant speaks of another tenant, unless there is one tenant`() {
            jdbc.execute("create unique index ux_contract_note_title on contract_note (title)")
            try {
                val violation =
                    refused {
                        em.persist(note("A"))
                        em.persist(note("B"))
                    }
                assertEquals("ux_contract_note_title", violation.constraintName)
                assertEquals(true, rules.ruleOf(violation)!!.acrossTenants)
                val single = TenancyOptions(mode = TenancyMode.SINGLE, builtInTenantId = ids.next())
                val alone = CatalogUniqueRules({ factory }, { dataSource }, { single })
                assertEquals(false, alone.ruleOf(violation)!!.acrossTenants)
                assertEquals(listOf("title"), alone.ruleOf(violation)!!.properties)
            } finally {
                val on = if (ContractDatabase.isMySql) " on contract_note" else ""
                jdbc.execute("drop index ux_contract_note_title$on")
            }
        }

        @Test
        fun `a rule of data that has no tenant is not across tenants, and an unknown one is not known`() {
            jdbc.execute("create unique index ux_contract_label_name on contract_label (name)")
            try {
                val violation =
                    refused {
                        em.persist(ContractLabel(ids.next(), "one"))
                        em.persist(ContractLabel(ids.next(), "one"))
                    }
                val rule = rules.ruleOf(violation)!!
                assertEquals(listOf("name"), rule.properties)
                assertFalse(rule.acrossTenants)
                assertNull(rules.ruleOf(UniqueViolationException("ux_nothing", tableName = "contract_label")))
                assertNull(rules.ruleOf(UniqueViolationException(null)))
                // A server that names no table: the name is of one rule only.
                assertEquals(listOf("name"), rules.ruleOf(UniqueViolationException("ux_contract_label_name"))?.properties)
            } finally {
                val on = if (ContractDatabase.isMySql) " on contract_label" else ""
                jdbc.execute("drop index ux_contract_label_name$on")
            }
        }

        // The database's message holds the value that was sent ("Duplicate entry 'x' for key ..."): no log line has it.
        @Test
        fun `no log line holds the value of a unique violation`(output: CapturedOutput) {
            // Short: the database cuts a long key value in its message.
            val value = "kept-" + ids.next().toString().takeLast(8)
            val violation =
                refused {
                    em.persist(note(value))
                    em.persist(note(value))
                }
            assertFalse(value in output.all, "the value is in the log")
            assertFalse(violation.message!!.contains(value))
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
