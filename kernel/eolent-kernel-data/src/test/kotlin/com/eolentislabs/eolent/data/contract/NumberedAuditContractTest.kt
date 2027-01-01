package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditEntryFactory
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The audit entry of a record that takes a number holds the number it was given (hub ADR 0056). */
@SpringBootTest(classes = [ContractApp::class])
class NumberedAuditContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val sequences: SequenceAdmin,
        private val em: EntityManager,
        private val jdbc: JdbcTemplate,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenant = ids.next()
        private val series = "contract.invoice:audit"
        private val trail = trail()

        @BeforeEach
        fun clear() {
            for (table in listOf("contract_invoice", "contract_note", "eolent_sequence", "eolent_outbox")) jdbc.update("delete from $table")
            inTenant { sequences.ensure(series) }
        }

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(tenant, block)

        // A create as a module writes it: the record is persisted and its entry recorded before the save numbers it.
        private fun create(outbox: Outbox) {
            val invoice = ContractInvoice(ids.next(), series).numbered().also(em::persist)
            trail.recordChangeAfterNumbering(outbox, "billing", "Invoice", AuditKind.CREATE, invoice.id.toString()) {
                AuditChanges.between(null, JsonNodeFactory.instance.objectNode().put("number", invoice.number))
            }
        }

        // The kind and the number of each entry, in the order of the numbers.
        private fun entries(): List<Pair<String, String?>> =
            jdbc
                .queryForList("select type, json from eolent_outbox")
                .filter { it["type"] == AuditEntryFactory.ENTRY_EVENT }
                .map { data(it["json"].toString()) }
                .map { entry ->
                    val number = entry.path("changes").firstOrNull { it.path("path").asString() == "/number" }
                    entry.path("kind").asString() to number?.path("new")?.asString()
                }.sortedBy { it.second.orEmpty() }

        private fun data(envelope: String): JsonNode {
            val read = JsonMapper.shared().readTree(envelope)
            assertEquals(read.path("id").asString(), read.path("data").path("id").asString())
            return read.path("data")
        }

        @Test
        fun `the entry of a create holds the number, and a refused create leaves none`() {
            inTenant { unitOfWork.run { create(it) } }
            inTenant { unitOfWork.run { em.persist(ContractNote(ids.next(), "first", "taken")) } }
            // The database refuses the note at the save, after the number of the invoice was taken in its transaction.
            assertFailsWith<UniqueViolationException> {
                inTenant {
                    unitOfWork.run {
                        create(it)
                        em.persist(ContractNote(ids.next(), "second", "taken"))
                    }
                }
            }
            inTenant { unitOfWork.run { create(it) } }

            assertEquals(listOf<Pair<String, String?>>("create" to "INV-1", "create" to "INV-2"), entries())
        }

        @Test
        fun `the entries of an import hold the numbers, and a check leaves none`() {
            fun import(keep: Boolean) =
                inTenant {
                    unitOfWork.runBatch({ keep }) { batch ->
                        repeat(2) { batch.item { unitOfWork.run { create(it) } } }
                        unitOfWork.run { trail.recordImport(it, "billing", "Invoice", 2) }
                    }
                }

            import(keep = false)
            assertEquals(emptyList<Pair<String, String?>>(), entries())
            import(keep = true)

            // And the one entry of the import itself, which names no record.
            assertEquals(listOf("action" to null, "create" to "INV-1", "create" to "INV-2"), entries())
        }

        private fun trail(): AuditTrail {
            val modules =
                ModuleSet.of(
                    listOf(
                        manifest("billing", """"entities": [{ "name": "Invoice" }]"""),
                        manifest(
                            "audit",
                            """"entities": [{ "name": "AuditEntry" }], "events": [
                              { "name": "${AuditEntryFactory.ENTRY_EVENT}", "direction": "publishes", "entity": "AuditEntry" },
                              { "name": "${AuditEntryFactory.HOST_ENTRY_EVENT}", "direction": "publishes", "entity": "AuditEntry" }]""",
                        ),
                    ),
                )
            val events = EventEnvelopeFactory(modules, ids, Clock.systemUTC())
            return AuditTrail(modules, AuditEntryFactory(events, ids, Clock.systemUTC()))
        }

        private fun manifest(
            name: String,
            body: String,
        ) = ManifestReader.read("""{ "manifestVersion": "0.2", "name": "$name", "version": "1.0.0", $body }""", name)

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
