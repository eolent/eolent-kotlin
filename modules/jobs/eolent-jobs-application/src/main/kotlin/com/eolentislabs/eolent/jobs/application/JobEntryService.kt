package com.eolentislabs.eolent.jobs.application

import com.eolentislabs.eolent.jobs.contracts.JobEntries
import com.eolentislabs.eolent.kernel.events.TraceContext
import com.eolentislabs.eolent.kernel.jobs.JobTrigger
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.manifest.ManifestJob
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import com.eolentislabs.eolent.kernel.tenancy.BoundTenantProvider
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.scheduler.JobRunRecord
import com.eolentislabs.eolent.scheduler.JobRunStatus
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Adds entries to queued jobs (hub `spec/jobs.md` section 9), in the current tenant and the active unit of work. It
 * needs only the manifests, not the scheduler, so the code of a job may add entries too.
 */
public class JobEntryService(
    manifests: List<ModuleManifest>,
    private val store: JobsStore,
    private val boundTenants: BoundTenantProvider?,
    /** The built-in tenant of a `single` deployment: every tenant job runs there. */
    private val builtInTenantId: UUID?,
    private val clock: Clock,
) : JobEntries {
    private val queued: Map<String, Pair<String, ManifestJob>> =
        manifests
            .flatMap { manifest -> manifest.jobs.filter { it.queue }.map { it.name to (manifest.name to it) } }
            .toMap()

    override fun add(
        job: String,
        key: String,
    ) {
        require(key.isNotBlank() && key.length <= JobEntries.MAX_KEY_LENGTH) {
            "The key of an entry is a text of 1 to ${JobEntries.MAX_KEY_LENGTH} characters."
        }
        val (module, manifest) = requireNotNull(queued[job]) { "No installed module declares the queued job \"$job\"." }
        val tenantId = TenantContext.requireTenantId()
        if (manifest.tenancy == ManifestJob.Tenancy.BOUND_TENANT) {
            val bound = boundTenants?.boundTenant(module) ?: builtInTenantId
            check(bound == tenantId) {
                "The job \"$job\" is of a boundTenant module; its entries are added in the bound tenant only."
            }
        }
        // A load adds no entry (hub spec/jobs.md section 9).
        if (LoadScope.isActive) return
        store.addEntry(
            JobRunRecord(
                id = UUID.randomUUID(),
                job = job,
                tenantId = tenantId,
                scheduledAt = clock.instant().truncatedTo(ChronoUnit.MICROS),
                trigger = JobTrigger.QUEUE,
                status = JobRunStatus.QUEUED,
                attempt = 1,
                maxAttempts = manifest.retry.maxAttempts,
                traceparent = TraceContext.newTrace().traceparent,
                key = key,
            ),
        )
    }
}
