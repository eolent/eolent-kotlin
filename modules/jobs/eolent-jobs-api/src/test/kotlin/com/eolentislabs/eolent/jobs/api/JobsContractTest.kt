package com.eolentislabs.eolent.jobs.api

import com.eolentislabs.eolent.jobs.infrastructure.JdbcJobsStore
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.jobs.JobTrigger
import com.eolentislabs.eolent.kernel.manifest.ManifestJob
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.versioning.SemanticVersion
import com.eolentislabs.eolent.scheduler.AttemptOutcome
import com.eolentislabs.eolent.scheduler.ClaimResult
import com.eolentislabs.eolent.scheduler.JobRunRecord
import com.eolentislabs.eolent.scheduler.JobRunStatus
import com.eolentislabs.eolent.scheduler.JobScheduler
import com.eolentislabs.eolent.scheduler.JobSchedulerOptions
import com.eolentislabs.eolent.scheduler.JobTargets
import com.eolentislabs.eolent.scheduler.WorkingDayCalendars
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class TestClock(
    @Volatile var now: Instant,
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now
}

/**
 * The claim of hub ADR 0019 on this run's database (-Peolent.db): one run per occurrence however many instances race for
 * it, the job's lock, conditional attempts, and the takeover of an attempt whose instance stopped. If the unique-insert
 * claim does not hold here, decision IQ1 of the integrations plan is reopened.
 */
@SpringBootTest(
    classes = [JobsTestApplication::class],
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        // The application's own scheduler is off: only the instances of these tests run.
        "eolent.jobs.enabled=false",
    ],
)
class JobsContractTest
    @Autowired
    constructor(
        private val store: JdbcJobsStore,
        private val jdbc: JdbcTemplate,
        transactionManager: PlatformTransactionManager,
    ) {
        private val transaction = TransactionTemplate(transactionManager)

        private val clock = TestClock(Instant.parse("2026-12-07T05:59:00Z"))

        @BeforeEach
        fun clear() {
            jdbc.update("delete from eolent_job_run")
            jdbc.update("delete from eolent_job_active")
            jdbc.update("delete from eolent_job_schedule")
        }

        private fun run(
            tenantId: UUID?,
            at: Instant,
            job: String = "Contract.Count",
        ) = JobRunRecord(UUID.randomUUID(), job, tenantId, at, JobTrigger.SCHEDULE, JobRunStatus.QUEUED, 1, 3)

        @Test
        fun `of two instances racing for the same occurrences, exactly one claims each`() {
            val occurrences = (1..40).map { UUID.randomUUID() to Instant.parse("2026-12-07T06:00:00Z").plusSeconds(it * 60L) }
            val results = ConcurrentLinkedQueue<Pair<Int, ClaimResult>>()
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            val done =
                (0..1).map {
                    pool.submit {
                        barrier.await()
                        occurrences.forEachIndexed { index, (tenant, at) -> results += index to store.claim(run(tenant, at)) }
                    }
                }
            done.forEach { it.get(60, TimeUnit.SECONDS) }
            pool.shutdown()
            for (index in occurrences.indices) {
                assertEquals(
                    setOf(ClaimResult.CLAIMED, ClaimResult.TAKEN),
                    results
                        .filter {
                            it.first == index
                        }.map { it.second }
                        .toSet(),
                    "occurrence $index",
                )
            }
            assertEquals(40, jdbc.queryForObject("select count(*) from eolent_job_run", Int::class.java))
        }

        @Test
        fun `a run in progress holds the job's lock for its target only, and a skipped occurrence keeps its key`() {
            val tenant = UUID.randomUUID()
            val first = run(tenant, Instant.parse("2026-12-07T06:00:00Z"))
            assertEquals(ClaimResult.CLAIMED, store.claim(first))
            val next = run(tenant, Instant.parse("2026-12-07T06:01:00Z"))
            assertEquals(ClaimResult.BUSY, store.claim(next))
            assertEquals(false, store.exists(next.job, next.tenantKey, next.scheduledAt))
            assertTrue(store.recordSkipped(next.copy(status = JobRunStatus.SKIPPED)))
            assertEquals(false, store.recordSkipped(next.copy(id = UUID.randomUUID(), status = JobRunStatus.SKIPPED)))
            // Another tenant, and the host, are not locked by it.
            assertEquals(ClaimResult.CLAIMED, store.claim(run(UUID.randomUUID(), next.scheduledAt)))
            assertEquals(ClaimResult.CLAIMED, store.claim(run(null, next.scheduledAt)))
            // A host occurrence has one run however often it is claimed: its tenant key is never NULL.
            assertEquals(ClaimResult.TAKEN, store.claim(run(null, next.scheduledAt)))
        }

        @Test
        fun `an attempt is taken by one instance only, and a stale heartbeat or end is refused`() {
            val queued = run(UUID.randomUUID(), Instant.parse("2026-12-07T06:00:00Z"))
            store.claim(queued)
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            val starts =
                (0..1)
                    .map {
                        pool.submit<JobRunRecord?> {
                            barrier.await().let {
                                store.start(
                                    queued,
                                    "i$it",
                                    clock.now,
                                )
                            }
                        }
                    }.map { it.get() }
            pool.shutdown()
            val running = assertNotNull(starts.singleOrNull { it != null }, "exactly one instance starts the attempt: $starts")
            assertEquals(JobRunStatus.RUNNING, running.status)
            assertEquals(false, store.heartbeat(running, "someone-else", clock.now))
            assertTrue(store.heartbeat(running, running.owner!!, clock.now))
            assertTrue(
                store.finish(
                    running,
                    com.eolentislabs.eolent.scheduler.AttemptOutcome
                        .Failed("x", clock.now),
                    clock.now,
                ),
            )
            assertEquals(false, store.finish(running, com.eolentislabs.eolent.scheduler.AttemptOutcome.Succeeded, clock.now))
            assertNull(store.start(running, "i0", clock.now), "a run read as running cannot be started")
            // The retry succeeds: the run ends succeeded without the error of the attempt before.
            val retry = store.due(clock.now, DUE_LIMIT).single { it.id == queued.id }
            val second = assertNotNull(store.start(retry, "i1", clock.now))
            assertTrue(store.finish(second, com.eolentislabs.eolent.scheduler.AttemptOutcome.Succeeded, clock.now))
            assertNull(jdbc.queryForObject("select error from eolent_job_run where id = ?", String::class.java, uuid(queued.id)))
        }

        /**
         * Two instances schedule a daily job. Both decide on the occurrence; one claims it. The instance that runs it stops
         * in the middle of the attempt (its thread hangs and writes no heartbeats, as a killed process would); the other
         * takes the attempt over after the timeout and runs the next one. One run and one success for the occurrence, two
         * attempts (the interrupted one and the one that took it over).
         */
        @Test
        fun `two instances run each occurrence once, also when the instance running it stops`() {
            val attempts = ConcurrentLinkedQueue<String>()
            val hang = CountDownLatch(1)
            val job =
                ManifestJob(
                    "Contract.Count",
                    ManifestJob.Tenancy.PER_TENANT,
                    schedule = ManifestJob.Schedule("0 6 * * *"),
                    timeout = Duration.ofMinutes(1),
                    retry = ManifestJob.Retry(3, Duration.ofSeconds(30)),
                )
            val code =
                EolentJob { context ->
                    attempts += "${context.tenantId} ${context.attempt}"
                    if (context.attempt == 1 && context.tenantId == TENANT_A.id) hang.await()
                }
            val executor = Executors.newVirtualThreadPerTaskExecutor()

            fun instance(name: String) =
                JobScheduler(
                    listOf(ModuleManifest("0.2", "contract", SemanticVersion.parse("1.0.0"), jobs = listOf(job))),
                    listOf(JobRegistration(job.name, code)),
                    store,
                    WorkingDayCalendars(),
                    JobTargets(ActiveTenantList { listOf(TENANT_A.id, TENANT_B.id) }),
                    clock,
                    JobSchedulerOptions(owner = name),
                    executor,
                )
            val a = instance("a")
            val b = instance("b")
            a.round()
            b.round()
            clock.now = Instant.parse("2026-12-07T06:00:01Z")
            val barrier = CyclicBarrier(2)
            listOf(a, b).map { s -> Thread.ofVirtual().start { barrier.await().let { s.round() } } }.forEach(Thread::join)
            awaitUntil { attempts.size == 2 }
            // Tenant B's end has to be recorded before the clock moves: a run still in progress would look stalled to the
            // other instance and be run a second time.
            awaitUntil { TENANT_B.id.toString() to "succeeded" in runs() }
            // Tenant A's attempt hangs; whichever instance runs it is now "stopped": it supervises nothing any more.
            val stalled =
                jdbc.queryForObject(
                    "select owner_name from eolent_job_run where tenant_id = ?",
                    String::class.java,
                    uuid(TENANT_A.id),
                )
            val survivor = if (stalled == "a") b else a
            clock.now = clock.now.plus(Duration.ofSeconds(61))
            survivor.round()
            clock.now = clock.now.plus(Duration.ofSeconds(30))
            survivor.round()
            awaitUntil { attempts.size == 3 }
            awaitUntil { runs().all { it.second == "succeeded" } }
            assertEquals(listOf(TENANT_A.id.toString() to "succeeded", TENANT_B.id.toString() to "succeeded"), runs().sortedBy { it.first })
            assertEquals(
                2,
                jdbc.queryForObject("select attempt from eolent_job_run where tenant_id = ?", Int::class.java, uuid(TENANT_A.id)),
            )
            assertEquals(listOf("${TENANT_A.id} 1", "${TENANT_A.id} 2", "${TENANT_B.id} 1"), attempts.sorted())
            // The stopped instance's attempt ends late: nothing is recorded for it.
            hang.countDown()
            Thread.sleep(200)
            assertEquals(
                2,
                jdbc.queryForObject("select attempt from eolent_job_run where tenant_id = ?", Int::class.java, uuid(TENANT_A.id)),
            )
            assertEquals(2, runs().size)
            executor.close()
        }

        private fun entry(
            tenantId: UUID,
            at: Instant,
            key: String,
        ) = run(tenantId, at, "Contract.Queue").copy(trigger = JobTrigger.QUEUE, key = key)

        @Test
        fun `entries are stored apart from occurrences, one instance takes each, and a failed one is queued again`() {
            val tenant = UUID.randomUUID()
            val jobs = listOf("Contract.Queue")
            val at = clock.now
            val first = entry(tenant, at, "a")
            assertFailsWith<IllegalStateException> { store.addEntry(first) }
            // Two entries added at one instant are two entries, and neither locks the job.
            transaction.executeWithoutResult {
                store.addEntry(first)
                store.addEntry(entry(tenant, at, "b"))
            }
            assertEquals(emptyList(), store.due(at, DUE_LIMIT))
            assertEquals(listOf(tenant), store.dueEntryTenants(at, jobs))
            val due = store.dueEntries(tenant, at, jobs, DUE_LIMIT)
            assertEquals(setOf("a", "b"), due.map { it.key }.toSet())
            val taken = due.single { it.key == "a" }
            val running = assertNotNull(store.start(taken, "i0", at))
            assertNull(store.start(taken, "i1", at))
            assertTrue(store.finish(running, AttemptOutcome.Failed("x", null), at))
            store.createSchedule("Contract.Queue", tenant, at)
            store.setPaused("Contract.Queue", tenant, true, at)
            assertEquals(emptyList(), store.dueEntryTenants(at, jobs))
            assertEquals(emptyList(), store.dueEntries(tenant, at, jobs, DUE_LIMIT))
            store.setPaused("Contract.Queue", tenant, false, at)

            assertEquals(false, store.requeue(taken.id, UUID.randomUUID(), at))
            assertEquals(0, store.requeueFailed("Contract.Queue", tenant, at.minusSeconds(1), at, DUE_LIMIT))
            assertEquals(1, store.requeueFailed("Contract.Queue", tenant, at, at, DUE_LIMIT))
            assertEquals(false, store.requeue(taken.id, tenant, at), "it is no longer failed")
            val again = store.dueEntries(tenant, at, jobs, DUE_LIMIT).single { it.id == taken.id }
            assertEquals(1, again.attempt)
            assertNull(again.error)
            assertEquals("a", again.key)
        }

        private fun runs(): List<Pair<String, String>> =
            jdbc.query("select tenant_id, status from eolent_job_run") { rs, _ ->
                (rs.getObject("tenant_id")?.let { bytesOrUuid(it) } ?: "host") to rs.getString("status")
            }

        private fun bytesOrUuid(value: Any): String =
            if (value is ByteArray) {
                java.nio.ByteBuffer
                    .wrap(value)
                    .let { UUID(it.long, it.long) }
                    .toString()
            } else {
                value.toString()
            }

        private fun uuid(id: UUID): Any =
            if (jdbc.dataSource!!
                    .connection
                    .use { it.metaData.databaseProductName }
                    .contains("MySQL", ignoreCase = true)
            ) {
                java.nio.ByteBuffer
                    .allocate(16)
                    .putLong(id.mostSignificantBits)
                    .putLong(id.leastSignificantBits)
                    .array()
            } else {
                id
            }

        private fun awaitUntil(condition: () -> Boolean) {
            val until = System.nanoTime() + 10_000_000_000L
            while (!condition()) {
                check(System.nanoTime() < until) { "The condition did not become true within 10 seconds." }
                Thread.sleep(10)
            }
        }

        companion object {
            const val DUE_LIMIT = 10

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
