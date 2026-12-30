package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.jobs.contracts.JobEntries
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val QUEUE_JOB = "Widgets.Jobs.Queue"

/** The attempts of one set of an entry, as the job's manifest says. */
private const val QUEUE_ATTEMPTS = 3

/** The body of the test-only operation (hub `spec/jobs.md` section 9.5). */
data class QueueEntriesRequest(
    val keys: List<String>? = null,
    val refuse: Boolean = false,
)

/**
 * What the hub's `workQueue` category needs of the sample: a test-only operation outside `/api/` that changes data and adds
 * one entry per key in the same unit of work, or refuses the change. It needs a signed-in tenant principal, and the host
 * refuses to start with it under a production profile.
 */
@RestController
class QueueConformanceController(
    private val entries: JobEntries,
    private val widgets: WidgetsController,
    private val unitOfWork: UnitOfWork,
    environment: Environment,
) {
    init {
        check(!environment.acceptsProfiles(Profiles.of("production", "prod"))) {
            "The conformance queue operation is a test-only operation: a production host does not start with it."
        }
    }

    @PostMapping("/conformance/queue")
    fun add(
        @RequestBody body: QueueEntriesRequest,
    ): ResponseEntity<Void> {
        val caller = TenantContext.currentCaller ?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        val tenantId = caller.tenantId ?: return ResponseEntity.status(HttpStatus.FORBIDDEN).build()
        TenantContext.run(tenantId, caller) {
            unitOfWork.run { outbox ->
                widgets.add(outbox, "queued entries")
                body.keys.orEmpty().forEach { entries.add(QUEUE_JOB, it) }
                // The change and its entries are dropped together: nothing of them is committed.
                if (body.refuse) {
                    throw ValidationException(listOf(ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/refuse"))))
                }
            }
        }
        return ResponseEntity.ok().build()
    }
}

/**
 * Creates one widget for each entry it succeeds with. A key that starts with `fail-` fails every attempt; one that starts
 * with `later-` fails every attempt of its first set, so it succeeds once a person has run it again (counted in memory: the
 * sample runs as one instance).
 */
@Configuration(proxyBeanMethods = false)
class QueueConformanceJob {
    private val tried = ConcurrentHashMap<UUID, Int>()

    @Bean
    fun queueJob(
        widgets: WidgetsController,
        unitOfWork: UnitOfWork,
    ): JobRegistration =
        JobRegistration(
            QUEUE_JOB,
            EolentJob { context ->
                val key = context.key.orEmpty()
                val failsNow =
                    key.startsWith("fail-") ||
                        (key.startsWith("later-") && tried.merge(context.runId, 1, Int::plus)!! <= QUEUE_ATTEMPTS)
                check(!failsNow) { "The sample entry fails on purpose." }
                unitOfWork.run { widgets.add(it, "made for an entry") }
            },
        )
}
