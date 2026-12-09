package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.JdbcIdempotencyStore
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyConflictException
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyResponse
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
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
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shared data contract of `Idempotency-Key` (hub spec/api-conventions.md section 7): the claim is saved with the work
 * of the request, only one of two requests with a key commits, and the response is stored for repeats.
 */
@SpringBootTest(classes = [ContractApp::class])
class IdempotencyContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val store: JdbcIdempotencyStore,
        private val em: EntityManager,
        private val jdbc: JdbcTemplate,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenant = ids.next()
        private val subject = "${ids.next()}@$tenant"
        private val key = "key-" + UUID.randomUUID()
        private val response = IdempotencyResponse(201, "application/json", "/api/v1/notes/1", "\"v1\"", """{"id":1}""".toByteArray())

        @BeforeEach
        fun clear() {
            for (table in listOf("contract_note", "eolent_idempotency", "eolent_outbox")) jdbc.update("delete from $table")
        }

        private fun count(table: String): Int = jdbc.queryForObject("select count(*) from $table", Int::class.java)!!

        private fun note() = ContractNote(ids.next(), "title", "C-" + UUID.randomUUID().toString().take(8), Instant.now())

        // One request, as the web layer runs it: claim, the work in a unit of work, then complete. On its own thread,
        // like a request.
        private fun <T> request(block: () -> T): T =
            Executors.newVirtualThreadPerTaskExecutor().use { it.submit<T> { TenantContext.inTenant(tenant, block) }.get() }

        @Test
        fun `the claim commits with the work, and the stored response answers repeats`() {
            val stored =
                request {
                    store.claim(subject, key, "hash-1")
                    unitOfWork.run { em.persist(note()) }
                    assertEquals("hash-1", assertNotNull(store.find(subject, key)).requestHash)
                    assertNull(store.find(subject, key)?.response, "no response before it is complete")
                    store.complete(subject, key, response)
                }
            assertTrue(stored)
            val record = assertNotNull(store.find(subject, key))
            assertEquals(201, record.response?.status)
            assertEquals("/api/v1/notes/1", record.response?.location)
            assertEquals("""{"id":1}""", record.response?.body?.decodeToString())
        }

        @Test
        fun `a completed claim with a longer retention keeps it, so a repeat on day 2 is still answered`() {
            request {
                store.claim(subject, key, "incoming", java.time.Duration.ofDays(7))
                unitOfWork.run { em.persist(note()) }
                store.complete(subject, key, response)
            }
            val expires =
                jdbc.queryForObject("select expires_at from eolent_idempotency where idem_key = ?", java.sql.Timestamp::class.java, key)!!
            // At least six days ahead: the 24 hours of a response would end on day 2.
            assertTrue(
                expires.toInstant() >
                    java.time.Instant
                        .now()
                        .plus(java.time.Duration.ofDays(6)),
                "expires at $expires",
            )
            assertNotNull(store.find(subject, key)?.response)
        }

        @Test
        fun `a request that does not commit leaves no claim and cannot store a response`() {
            request {
                store.claim(subject, key, "hash-1")
                assertFailsWith<IllegalStateException> {
                    unitOfWork.run {
                        em.persist(note())
                        error("the use case failed")
                    }
                }
                assertFalse(store.complete(subject, key, response))
            }
            assertEquals(0, count("eolent_idempotency"))
            assertEquals(0, count("contract_note"))
        }

        @Test
        fun `a released claim lets a repeat run again`() {
            request {
                store.claim(subject, key, "hash-1")
                unitOfWork.run { em.persist(note()) }
                store.release(subject, key)
            }
            assertNull(store.find(subject, key))
        }

        @Test
        fun `of two requests with one key only the first commit saves its work, the other loses with a conflict`() {
            request {
                store.claim(subject, key, "hash-1")
                unitOfWork.run { em.persist(note()) }
                store.complete(subject, key, response)
            }
            request {
                store.claim(subject, key, "hash-1")
                assertFailsWith<IdempotencyConflictException> { unitOfWork.run { em.persist(note()) } }
            }
            assertEquals(1, count("contract_note"), "the loser's work was rolled back with its claim")
            assertEquals(201, store.find(subject, key)?.response?.status)
        }

        @Test
        fun `an expired key can be used again`() {
            request {
                store.claim(subject, key, "hash-old")
                unitOfWork.run { em.persist(note()) }
                store.release(subject, key)
            }
            jdbc.update(
                "insert into eolent_idempotency (id, subject, idem_key, request_hash, completed, created_at, expires_at) " +
                    "values (?, ?, ?, ?, ?, ?, ?)",
                ContractDatabase.bind(ids.next()),
                subject,
                key,
                "hash-old",
                false,
                ContractDatabase.instant(Instant.now().minusSeconds(3600)),
                ContractDatabase.instant(Instant.now().minusSeconds(60)),
            )
            assertNull(store.find(subject, key), "an expired row does not count")
            request {
                store.claim(subject, key, "hash-new")
                unitOfWork.run { em.persist(note()) }
            }
            assertEquals("hash-new", store.find(subject, key)?.requestHash)
            assertEquals(1, count("eolent_idempotency"))
        }

        @Test
        fun `a claim survives a repeated attempt and is saved by the one that commits`() {
            val noteId = TenantContext.inTenant(tenant) { unitOfWork.run { note().also(em::persist).id } }
            val attempts = AtomicInteger()
            val stored =
                request {
                    store.claim(subject, key, "hash-1")
                    unitOfWork.runRetryingConflicts {
                        val mine = em.find(ContractNote::class.java, noteId)
                        if (attempts.incrementAndGet() == 1) {
                            Executors.newVirtualThreadPerTaskExecutor().use { other ->
                                other
                                    .submit {
                                        TenantContext.inTenant(tenant) {
                                            unitOfWork.run {
                                                em.find(ContractNote::class.java, noteId).title =
                                                    "theirs"
                                            }
                                        }
                                    }.get()
                            }
                        }
                        mine.title = "mine"
                    }
                    store.complete(subject, key, response)
                }
            assertEquals(2, attempts.get())
            assertTrue(stored)
            assertEquals(201, store.find(subject, key)?.response?.status)
        }

        @Test
        fun `expired keys are pruned, live ones kept`() {
            request {
                store.claim(subject, key, "hash-1")
                unitOfWork.run { em.persist(note()) }
                store.complete(subject, key, response)
            }
            assertEquals(0, store.pruneExpired(Instant.now(), 100))
            assertEquals(1, store.pruneExpired(Instant.now().plusSeconds(25 * 3600), 100))
            assertEquals(0, count("eolent_idempotency"))
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
