package com.eolentislabs.eolent.scheduler

import com.eolentislabs.eolent.kernel.events.SystemComponent
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.jobs.JobTrigger
import com.eolentislabs.eolent.kernel.manifest.ManifestJob
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.BoundTenantProvider
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.kernel.versioning.SemanticVersion
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MutableClock(
    var now: Instant,
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(duration: Duration) {
        now += duration
    }
}

class JobSchedulerTest {
    private val clock = MutableClock(Instant.parse("2026-12-07T00:00:00Z"))
    private val store = InMemoryJobRunStore()
    private val direct = Executor { it.run() }
    private val alpha = UUID.fromString("00000000-0000-7000-8000-00000000000a")
    private val beta = UUID.fromString("00000000-0000-7000-8000-00000000000b")
    private val seen = ConcurrentLinkedQueue<String>()

    private fun job(
        name: String,
        tenancy: ManifestJob.Tenancy = ManifestJob.Tenancy.HOST,
        cron: String? = "0 6 * * *",
        calendar: String? = null,
        missedRuns: ManifestJob.MissedRuns = ManifestJob.MissedRuns.RUN_ONCE,
        timeout: Duration = Duration.ofMinutes(10),
        retry: ManifestJob.Retry = ManifestJob.Retry(),
    ) = ManifestJob(
        name,
        tenancy,
        schedule = cron?.let { ManifestJob.Schedule(it, "UTC", calendar) },
        timeout = timeout,
        retry = retry,
        missedRuns = missedRuns,
    )

    private fun module(vararg jobs: ManifestJob) = ModuleManifest("0.2", "rates", SemanticVersion.parse("1.0.0"), jobs = jobs.toList())

    private val recording =
        EolentJob { context ->
            seen += "${context.jobName} ${TenantContext.currentTenantId} ${context.attempt} ${SystemComponent.current?.extensions}"
        }

    private fun scheduler(
        vararg jobs: Pair<ManifestJob, EolentJob>,
        targets: JobTargets = JobTargets(activeTenants = ActiveTenantList { listOf(alpha, beta) }),
        executor: Executor = direct,
        owner: String = "a",
    ) = JobScheduler(
        listOf(module(*jobs.map { it.first }.toTypedArray())),
        jobs.map { JobRegistration(it.first.name, it.second) },
        store,
        WorkingDayCalendars(),
        targets,
        clock,
        JobSchedulerOptions(owner = owner),
        executor,
    )

    @Test
    fun `an occurrence runs once, on time, with the system actor naming the job and the run`() {
        val scheduler = scheduler(job("Rates.Load") to recording)
        scheduler.round() // 00:00: the job becomes known; nothing is due.
        assertThat(store.all).isEmpty()
        clock.now = Instant.parse("2026-12-07T06:00:05Z")
        scheduler.round()
        scheduler.round()
        val run = store.all.single()
        assertThat(run.status).isEqualTo(JobRunStatus.SUCCEEDED)
        assertThat(run.scheduledAt).isEqualTo(Instant.parse("2026-12-07T06:00:00Z"))
        assertThat(run.tenantKey).isEqualTo(JobRuns.HOST_TENANT_KEY)
        assertThat(seen.single()).isEqualTo("Rates.Load null 1 {x-component=Rates.Load, x-jobRun=${run.id}}")
    }

    @Test
    fun `installing a module starts no catch-up run`() {
        clock.now = Instant.parse("2026-12-07T12:00:00Z")
        scheduler(job("Rates.Load") to recording).round()
        assertThat(store.all).isEmpty()
    }

    @Test
    fun `missed runs run the latest one once, or none with skip`() {
        val scheduler = scheduler(job("Rates.Once") to recording, job("Rates.Skip", missedRuns = ManifestJob.MissedRuns.SKIP) to recording)
        scheduler.round()
        clock.now = Instant.parse("2026-12-10T09:00:00Z") // three occurrences fell while nothing ran
        scheduler.round()
        assertThat(store.all.map { it.job to it.scheduledAt })
            .containsExactly("Rates.Once" to Instant.parse("2026-12-10T06:00:00Z"))
        // The next occurrence on time runs for both.
        clock.now = Instant.parse("2026-12-11T06:00:01Z")
        scheduler.round()
        assertThat(store.all.filter { it.scheduledAt == Instant.parse("2026-12-11T06:00:00Z") }.map { it.job })
            .containsExactlyInAnyOrder("Rates.Once", "Rates.Skip")
    }

    @Test
    fun `a day that is not a working day gets no run`() {
        val scheduler = scheduler(job("Rates.Load", calendar = "workingDays:CZ") to recording)
        clock.now = Instant.parse("2026-12-23T07:00:00Z")
        scheduler.round()
        clock.now = Instant.parse("2026-12-24T06:00:01Z") // Štědrý den
        scheduler.round()
        assertThat(store.all).isEmpty()
        clock.now = Instant.parse("2026-12-28T06:00:01Z") // Monday
        scheduler.round()
        assertThat(store.all.single().scheduledAt).isEqualTo(Instant.parse("2026-12-28T06:00:00Z"))
    }

    @Test
    fun `a perTenant job runs once per active tenant, in that tenant`() {
        val scheduler = scheduler(job("Rates.Load", ManifestJob.Tenancy.PER_TENANT) to recording)
        scheduler.round()
        clock.now = Instant.parse("2026-12-07T06:00:01Z")
        scheduler.round()
        assertThat(store.all.map { it.tenantId }).containsExactlyInAnyOrder(alpha, beta)
        assertThat(seen.map { it.split(' ')[1] }).containsExactlyInAnyOrder(alpha.toString(), beta.toString())
    }

    @Test
    fun `a suspended bound tenant gets no scheduled run`() {
        var status = TenantStatus.SUSPENDED
        val directory =
            object : TenantDirectory {
                override fun findById(id: UUID) = TenantInfo(id, "alpha", status)

                override fun findBySlug(slug: String) = null
            }
        val targets = JobTargets(boundTenants = BoundTenantProvider { alpha }, directory = directory)
        val scheduler = scheduler(job("Rates.Load", ManifestJob.Tenancy.BOUND_TENANT) to recording, targets = targets)
        scheduler.round()
        clock.now = Instant.parse("2026-12-07T06:00:01Z")
        scheduler.round()
        assertThat(store.all).isEmpty()
        // Reactivated: the tenant becomes a target now, so the occurrences while it was suspended are not missed runs.
        status = TenantStatus.ACTIVE
        clock.now = Instant.parse("2026-12-08T05:00:00Z")
        scheduler.round()
        assertThat(store.all).isEmpty()
        clock.now = Instant.parse("2026-12-08T06:00:01Z")
        scheduler.round()
        assertThat(store.all.single().tenantId).isEqualTo(alpha)
    }

    @Test
    fun `a bound tenant the directory does not know gets no scheduled run`() {
        val directory =
            object : TenantDirectory {
                override fun findById(id: UUID): TenantInfo? = null

                override fun findBySlug(slug: String) = null
            }
        val targets = JobTargets(boundTenants = BoundTenantProvider { alpha }, directory = directory)
        val scheduler = scheduler(job("Rates.Load", ManifestJob.Tenancy.BOUND_TENANT) to recording, targets = targets)
        scheduler.round()
        clock.now = Instant.parse("2026-12-07T06:00:01Z")
        scheduler.round()
        assertThat(store.all).isEmpty()
    }

    @Test
    fun `an occurrence that falls while a run is in progress is recorded skipped`() {
        val scheduler = scheduler(job("Rates.Load") to recording)
        scheduler.round()
        val manual = scheduler.newRun("Rates.Load", null, JobTrigger.MANUAL, JobRunStarter("user", UUID.randomUUID()), clock.instant())!!
        assertThat(store.claim(manual)).isEqualTo(ClaimResult.CLAIMED)
        assertThat(store.claim(scheduler.newRun("Rates.Load", null, JobTrigger.MANUAL, null, clock.instant() + Duration.ofSeconds(1))!!))
            .isEqualTo(ClaimResult.BUSY)
        clock.now = Instant.parse("2026-12-07T06:00:01Z")
        scheduler.round()
        assertThat(store.all.map { it.trigger to it.status })
            .containsExactly(JobTrigger.MANUAL to JobRunStatus.SUCCEEDED, JobTrigger.SCHEDULE to JobRunStatus.SKIPPED)
    }

    @Test
    fun `a failing job is retried with backoff and ends failed after its last attempt`() {
        val failing = EolentJob { throw IllegalStateException("The bank did not answer.") }
        val scheduler = scheduler(job("Rates.Load", retry = ManifestJob.Retry(3, Duration.ofMinutes(1))) to failing)
        scheduler.round()
        clock.now = Instant.parse("2026-12-07T06:00:00Z")
        scheduler.round()
        var run = store.all.single()
        assertThat(run.status).isEqualTo(JobRunStatus.RETRY_WAITING)
        assertThat(run.nextAttemptAt).isEqualTo(clock.now + Duration.ofMinutes(1))
        assertThat(run.error).isEqualTo("IllegalStateException: The bank did not answer.")
        clock.advance(Duration.ofSeconds(59))
        scheduler.round()
        assertThat(store.all.single().attempt).isEqualTo(1)
        clock.advance(Duration.ofSeconds(1))
        scheduler.round()
        run = store.all.single()
        assertThat(run.attempt).isEqualTo(2)
        assertThat(run.nextAttemptAt).isEqualTo(clock.now + Duration.ofMinutes(2))
        clock.advance(Duration.ofMinutes(2))
        scheduler.round()
        run = store.all.single()
        assertThat(run.status).isEqualTo(JobRunStatus.FAILED)
        assertThat(run.attempt).isEqualTo(3)
        assertThat(store.failed.single().id).isEqualTo(run.id)
        // The lock is released: the next occurrence runs.
        clock.now = Instant.parse("2026-12-08T06:00:00Z")
        scheduler.round()
        assertThat(store.all).hasSize(2)
    }

    @Test
    fun `the backoff doubles and stops at one hour`() {
        val minute = Duration.ofMinutes(1)
        assertThat((2..9).map { JobScheduler.backoff(minute, it).toMinutes() }).containsExactly(1, 2, 4, 8, 16, 32, 60, 60)
        assertThat(JobScheduler.backoff(Duration.ofHours(5), 2)).isEqualTo(Duration.ofHours(1))
    }

    @Test
    fun `an attempt past its timeout is cancelled and fails`() {
        val started = CountDownLatch(1)
        val stubborn =
            EolentJob { context ->
                started.countDown()
                while (true) {
                    context.checkNotCancelled()
                    Thread.sleep(5)
                }
            }
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val scheduler =
            scheduler(job("Rates.Load", timeout = Duration.ofMinutes(1), retry = ManifestJob.Retry(1)) to stubborn, executor = executor)
        scheduler.round()
        clock.now = Instant.parse("2026-12-07T06:00:00Z")
        scheduler.round()
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
        clock.advance(Duration.ofSeconds(30))
        scheduler.supervise()
        assertThat(store.all.single().heartbeatAt).isEqualTo(clock.now) // a third of a minute had passed
        clock.advance(Duration.ofSeconds(31))
        scheduler.supervise()
        awaitUntil { store.all.single().status == JobRunStatus.FAILED }
        assertThat(store.all.single().error).isEqualTo("The attempt exceeded its timeout of PT1M.")
        executor.close()
    }

    /**
     * Two instances: A starts the attempt and stops (its thread hangs and its heartbeats stop, as when the process is
     * killed). B takes the attempt over after the timeout and runs the next one: one run, one success, two attempts.
     */
    @Test
    fun `a stopped instance's attempt is taken over by another instance, once`() {
        val release = CountDownLatch(1)
        val attempts = ConcurrentLinkedQueue<String>()
        val code =
            EolentJob { context ->
                attempts += "${context.attempt}"
                if (context.attempt == 1) release.await()
            }
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val definition = job("Rates.Load", timeout = Duration.ofMinutes(1), retry = ManifestJob.Retry(3, Duration.ofSeconds(30)))
        val a = scheduler(definition to code, executor = executor, owner = "a")
        val b = scheduler(definition to code, executor = executor, owner = "b")
        a.round()
        clock.now = Instant.parse("2026-12-07T06:00:00Z")
        a.round()
        awaitUntil { attempts.size == 1 }
        b.round() // B sees the run running with a fresh heartbeat: nothing to do.
        assertThat(store.all.single().owner).isEqualTo("a")
        clock.advance(Duration.ofSeconds(61)) // A writes no heartbeats any more
        b.round()
        var run = store.all.single()
        assertThat(run.status).isEqualTo(JobRunStatus.RETRY_WAITING)
        assertThat(run.error).isEqualTo("The instance running the attempt stopped.")
        clock.advance(Duration.ofSeconds(30))
        b.round()
        awaitUntil { store.all.single().status == JobRunStatus.SUCCEEDED }
        run = store.all.single()
        assertThat(run.attempt).isEqualTo(2)
        // A's attempt ends late: its result is not recorded, and its heartbeat is refused.
        a.supervise()
        release.countDown()
        awaitUntil { a.attemptsInFlight == 0 }
        assertThat(store.all.single().status).isEqualTo(JobRunStatus.SUCCEEDED)
        assertThat(attempts).containsExactly("1", "2")
        executor.close()
    }

    @Test
    fun `the start fails when a job and its code do not match, or a tenant job has no tenants`() {
        assertThatThrownBy {
            JobScheduler(listOf(module(job("Rates.Load"))), emptyList(), store, WorkingDayCalendars(), JobTargets(), clock)
        }.hasMessageContaining("has no registration")
        assertThatThrownBy {
            JobScheduler(
                listOf(module()),
                listOf(JobRegistration("Rates.Other", recording)),
                store,
                WorkingDayCalendars(),
                JobTargets(),
                clock,
            )
        }.hasMessageContaining("names no job")
        assertThatThrownBy {
            scheduler(job("Rates.Load", ManifestJob.Tenancy.PER_TENANT) to recording, targets = JobTargets())
        }.hasMessageContaining("nothing lists the active tenants")
        assertThatThrownBy {
            scheduler(job("Rates.Load", calendar = "company") to recording)
        }.hasMessageContaining("\"company\"")
        assertThatThrownBy {
            scheduler(job("Rates.Load", timeout = Duration.ofSeconds(5)) to recording)
        }.hasMessageContaining("at least PT10S")
    }

    @Test
    fun `a round refuses to run inside a tenant scope`() {
        val scheduler = scheduler(job("Rates.Load") to recording)
        assertThatThrownBy { TenantContext.inTenant(alpha) { scheduler.round() } }.isInstanceOf(IllegalStateException::class.java)
    }

    private fun queued(name: String) = ManifestJob(name, ManifestJob.Tenancy.PER_TENANT, runPermission = "Rates.Jobs.Run", queue = true)

    private fun addEntry(
        scheduler: JobScheduler,
        tenantId: UUID,
        key: String,
    ) {
        clock.advance(Duration.ofSeconds(1))
        store.addEntry(scheduler.newRun("Rates.Send", tenantId, JobTrigger.QUEUE, null, clock.instant())!!.copy(key = key))
    }

    private val entryKeys =
        EolentJob { context -> seen += "${if (TenantContext.currentTenantId == alpha) "alpha" else "beta"} ${context.key}" }

    private fun entryScheduler(
        share: Int,
        executor: Executor = direct,
        tenants: List<UUID> = listOf(alpha, beta),
    ) = JobScheduler(
        listOf(module(queued("Rates.Send"), job("Rates.Load", cron = null))),
        listOf(JobRegistration("Rates.Send", entryKeys), JobRegistration("Rates.Load", recording)),
        store,
        WorkingDayCalendars(),
        JobTargets(activeTenants = ActiveTenantList { tenants }),
        clock,
        JobSchedulerOptions(owner = "a", maxConcurrentAttempts = 1, maxConcurrentEntries = share),
        executor,
    )

    @Test
    fun `tenants with waiting entries take turns, one entry each`() {
        val scheduler = entryScheduler(share = 1)
        listOf("1", "2", "3").forEach { addEntry(scheduler, alpha, it) }
        addEntry(scheduler, beta, "1")
        repeat(4) { scheduler.round() }
        assertThat(seen.toList()).containsExactly("alpha 1", "beta 1", "alpha 2", "alpha 3")
        assertThat(store.all.map { it.status }).containsOnly(JobRunStatus.SUCCEEDED)
    }

    @Test
    fun `waiting entries never take the place of a run`() {
        val held = ConcurrentLinkedQueue<Runnable>()
        val scheduler = entryScheduler(share = 2, executor = { held.add(it) })
        listOf("1", "2", "3").forEach { addEntry(scheduler, alpha, it) }
        scheduler.round()
        assertThat(scheduler.attemptsInFlight).isEqualTo(2)
        store.claim(scheduler.newRun("Rates.Load", alpha, JobTrigger.MANUAL, null, clock.instant())!!)
        scheduler.round()
        assertThat(scheduler.attemptsInFlight).isEqualTo(3)
        while (true) held.poll()?.run() ?: break
    }

    @Test
    fun `entries of a paused job or of a tenant that is not active wait`() {
        val scheduler = entryScheduler(share = 4, tenants = listOf(alpha))
        addEntry(scheduler, alpha, "1")
        addEntry(scheduler, beta, "1")
        store.setPaused("Rates.Send", alpha, true, clock.instant())
        scheduler.round()
        assertThat(seen).isEmpty()
        store.setPaused("Rates.Send", alpha, false, clock.instant())
        scheduler.round()
        assertThat(seen.toList()).containsExactly("alpha 1")
    }

    private fun awaitUntil(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < until) { "The condition did not become true within 5 seconds." }
            Thread.sleep(5)
        }
    }
}
