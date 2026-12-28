package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.SoftDeleteOperations
import com.eolentislabs.eolent.data.SoftDeleteTarget
import com.eolentislabs.eolent.data.SoftDeleteViews
import com.eolentislabs.eolent.kernel.access.RecordScope
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Clock
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The shared data contract of soft delete (hub spec/soft-delete.md): every database of the CI matrix runs it. */
@SpringBootTest(classes = [ContractApp::class])
class SoftDeleteContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val em: EntityManager,
        private val jdbc: JdbcTemplate,
        private val operations: SoftDeleteOperations,
        private val handler: NoteDeletions,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenant = ids.next()
        private val other = ids.next()
        private val docs = SoftDeleteTarget(ContractDoc::class.java, "contract", "Doc")
        private val person = Caller(PrincipalKind.USER, ids.next(), tenant)

        @BeforeEach
        fun clear() {
            jdbc.update("delete from contract_doc")
            jdbc.update("delete from contract_parcel")
            handler.seenDocs.clear()
        }

        private fun <T> asPerson(
            inTenant: UUID = tenant,
            block: () -> T,
        ): T = TenantContext.run(inTenant, Caller(PrincipalKind.USER, person.id, inTenant), block)

        private fun create(code: String): UUID =
            asPerson { unitOfWork.run { ContractDoc(ids.next(), code, "t $code").also(em::persist).id } }

        private fun remove(id: UUID) = asPerson { unitOfWork.run { em.remove(em.find(ContractDoc::class.java, id)!!) } }

        private fun codes(inTenant: UUID = tenant): List<String> =
            asPerson(inTenant) {
                unitOfWork.run { em.createQuery("select d.code from ContractDoc d order by d.code", String::class.java).resultList }
            }

        private fun rows(id: UUID): Map<String, Any?> =
            jdbc.queryForMap("select * from contract_doc where id = ?", ContractDatabase.bind(id))

        @Test
        fun `a delete keeps the row, sets the flag with the caller and the time, and hides it from every read`() {
            val keep = create("keep")
            val gone = create("gone")
            remove(gone)
            val row = rows(gone)
            assertTrue(row["is_deleted"].let { it == true || it == java.lang.Boolean.TRUE || it.toString() == "true" || it == 1 })
            assertNotNull(row["deleted_at"])
            // ContractDoc is not an owned entity (no record scope is involved): the caller comes from the tenant context alone.
            val byCaller = "select count(*) from contract_doc where id = ? and deleted_by = ?"
            val stamped =
                jdbc.queryForObject(byCaller, Long::class.javaObjectType, ContractDatabase.bind(gone), ContractDatabase.bind(person.id))
            assertEquals(1L, stamped, "deleted_by is the caller")
            assertEquals(1L, row["version"])
            assertEquals(listOf("keep"), codes())
            asPerson {
                unitOfWork.run {
                    assertNull(em.find(ContractDoc::class.java, gone))
                    assertNotNull(em.find(ContractDoc::class.java, keep))
                    assertEquals(1L, em.createQuery("select count(d) from ContractDoc d", Long::class.javaObjectType).singleResult)
                }
            }
            assertEquals(emptyList(), handler.seenDocs.toList(), "a soft delete is not a deletion for the handlers")
        }

        @Test
        fun `the tenant filter stays on when deleted rows are asked for`() {
            val mine = create("mine")
            remove(mine)
            val ofOthers = asPerson(other) { unitOfWork.run { ContractDoc(ids.next(), "theirs", "t").also(em::persist).id } }
            asPerson(other) { unitOfWork.run { em.remove(em.find(ContractDoc::class.java, ofOthers)!!) } }
            val seen =
                asPerson {
                    unitOfWork.run {
                        SoftDeleteViews.including(em) {
                            em
                                .createQuery(
                                    "select d.code from ContractDoc d where d.deletion.isDeleted = true",
                                    String::class.java,
                                ).resultList
                        }
                    }
                }
            assertEquals(listOf("mine"), seen)
            asPerson { unitOfWork.run { assertFailsWith<NotFoundException> { operations.findDeleted(ContractDoc::class.java, ofOthers) } } }
        }

        @Test
        fun `a second delete, a restore of a live row and a purge of a live row are not found`() {
            val id = create("a")
            asPerson {
                unitOfWork.run {
                    assertFailsWith<NotFoundException> {
                        operations.restore(docs, id, it)
                    }
                }
            }
            asPerson {
                unitOfWork.run {
                    assertFailsWith<NotFoundException> {
                        operations.purge(docs, id, it)
                    }
                }
            }
            remove(id)
            asPerson { unitOfWork.run { assertNull(em.find(ContractDoc::class.java, id)) } }
        }

        @Test
        fun `a deleted row keeps its unique value and a restore never clashes`() {
            val id = create("same")
            remove(id)
            assertFailsWith<UniqueViolationException> { create("same") }
            asPerson { unitOfWork.run { operations.restore(docs, id, it) } }
            assertEquals(listOf("same"), codes())
            val row = rows(id)
            assertNull(row["deleted_at"])
            assertNull(row["deleted_by"])
            assertEquals(2L, row["version"], "a delete and a restore each move the version")
        }

        @Test
        fun `a purge removes the row for good through the ordinary delete, so the handlers run`() {
            val id = create("p")
            remove(id)
            asPerson { unitOfWork.run { operations.purge(docs, id, it) } }
            assertEquals(0, jdbc.queryForObject("select count(*) from contract_doc", Int::class.java))
            assertEquals(listOf(id), handler.seenDocs.toList())
            // The value is free again.
            create("p")
        }

        @Test
        fun `the filter composes with the owner filter`() {
            val ann = RecordScope(ids.next(), emptySet())
            val bob = RecordScope(ids.next(), emptySet())

            fun parcel(
                scope: RecordScope,
                title: String,
            ) = TenantContext.inTenant(tenant) {
                RecordScopes.run(scope) { unitOfWork.run { ContractParcel(ids.next(), title).also(em::persist).id } }
            }

            fun titles(scope: RecordScope) =
                TenantContext.inTenant(tenant) {
                    RecordScopes.run(scope) {
                        unitOfWork.run {
                            em
                                .createQuery(
                                    "select p.title from ContractParcel p order by p.title",
                                    String::class.java,
                                ).resultList
                        }
                    }
                }
            val a1 = parcel(ann, "a1")
            parcel(ann, "a2")
            parcel(bob, "b1")
            TenantContext.inTenant(tenant) {
                RecordScopes.run(ann) { unitOfWork.run { em.remove(em.find(ContractParcel::class.java, a1)!!) } }
            }
            assertEquals(listOf("a2"), titles(ann))
            assertEquals(listOf("b1"), titles(bob))
            // Bob cannot reach Ann's deleted parcel even when he asks for deleted rows: the owner filter stays on.
            TenantContext.inTenant(tenant) {
                RecordScopes.run(bob) {
                    unitOfWork.run { assertFailsWith<NotFoundException> { operations.findDeleted(ContractParcel::class.java, a1) } }
                }
            }
        }

        @Test
        fun `a bulk delete is not a soft delete, but the filter confines it like a read`() {
            val live = create("live")
            val deleted = create("deleted")
            remove(deleted)
            val removed = asPerson { unitOfWork.run { em.createQuery("delete from ContractDoc").executeUpdate() } }
            assertEquals(1, removed, "the bulk statement reached the deleted row")
            assertEquals(
                0,
                jdbc.queryForObject("select count(*) from contract_doc where id = ?", Int::class.java, ContractDatabase.bind(live)),
            )
            assertEquals(
                1,
                jdbc.queryForObject("select count(*) from contract_doc where id = ?", Int::class.java, ContractDatabase.bind(deleted)),
            )
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
