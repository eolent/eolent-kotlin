package com.eolentislabs.eolent.jobs.api

import com.eolentislabs.eolent.jobs.application.JobService
import com.eolentislabs.eolent.jobs.application.JobView
import com.eolentislabs.eolent.jobs.application.NewHoliday
import com.eolentislabs.eolent.jobs.application.RunFilter
import com.eolentislabs.eolent.jobs.application.RunPosition
import com.eolentislabs.eolent.jobs.domain.Holiday
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.scheduler.JobRunRecord
import com.eolentislabs.eolent.scheduler.JobRunStatus
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.openapi.ApiNotNull
import com.eolentislabs.eolent.web.openapi.ApiRequired
import com.eolentislabs.eolent.web.security.EolentOperation
import com.fasterxml.jackson.annotation.JsonInclude
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

/** Who started a manual run. */
public data class JobStartedByResponse(
    val type: String,
    val id: UUID?,
)

/** A run (hub `spec/jobs.md` section 4). */
public data class JobRunResponse(
    val id: UUID,
    val job: String,
    val tenantId: UUID? = null,
    val scheduledAt: Instant,
    /** `schedule`, `manual`, `code` or `queue`. */
    val trigger: String,
    val startedBy: JobStartedByResponse? = null,
    /** `queued`, `running`, `retryWaiting`, `succeeded`, `failed` or `skipped`. */
    val status: String,
    val attempt: Int,
    val startedAt: Instant? = null,
    val finishedAt: Instant? = null,
    val nextAttemptAt: Instant? = null,
    val error: String? = null,
    val traceparent: String? = null,
    /** Only on an entry of a queued job: what it works on. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val key: String? = null,
)

/** How many failed entries a call put back in their queue. */
public data class JobRetryFailedResponse(
    val count: Int,
)

/** A job's schedule. */
public data class JobScheduleResponse(
    val cron: String,
    val timeZone: String,
    val calendar: String? = null,
)

/** A job (hub `spec/jobs.md` section 5). */
public data class JobResponse(
    val name: String,
    val displayName: String? = null,
    val description: String? = null,
    /** `host`, `perTenant` or `boundTenant`. */
    val tenancy: String,
    val schedule: JobScheduleResponse? = null,
    val nextOccurrenceAt: Instant? = null,
    val paused: Boolean,
    /** Whether this caller may start it now: it is not queued, and the caller holds its run permission. */
    val canBeStarted: Boolean,
    /** `true` for a queued job; left out otherwise. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @ApiNotNull
    val queue: Boolean? = null,
    /** `true` for a queued job whose failed entries this caller may run again; left out otherwise. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @ApiNotNull
    val canRetry: Boolean? = null,
)

/** The jobs, all on one page. */
public data class JobListResponse(
    val items: List<JobResponse>,
    val nextCursor: String?,
)

/** A holiday override (hub `spec/jobs.md` section 6). */
public data class HolidayResponse(
    val id: UUID,
    /** The day, `YYYY-MM-DD`. */
    val date: String,
    val calendar: String,
    /** `add` or `remove`. */
    val kind: String,
    val createdAt: Instant,
)

/** The holiday overrides of the tenant, all on one page. */
public data class HolidayListResponse(
    val items: List<HolidayResponse>,
    val nextCursor: String?,
)

/** The body of `jobsHolidaysCreate`. */
public data class CreateHolidayBody(
    @ApiRequired val date: String?,
    @ApiRequired val calendar: String?,
    /** `add` or `remove`. */
    @ApiRequired val kind: String?,
)

/** The operations of the jobs module (hub `spec/jobs.md` section 5); the host ones answer only host jobs and runs. */
@RestController
@Suppress("TooManyFunctions") // One handler per operation of the manifest.
public class JobsController(
    private val service: JobService,
    private val cursors: ListCursors,
) {
    @GetMapping("/api/v1/jobs")
    @EolentOperation("jobsJobsList")
    public fun jobs(): JobListResponse = JobListResponse(service.jobs(host = false).map(::show), null)

    @GetMapping("/api/v1/host-jobs")
    @EolentOperation("jobsHostJobsList")
    public fun hostJobs(): JobListResponse = JobListResponse(service.jobs(host = true).map(::show), null)

    @PostMapping("/api/v1/jobs/{jobName}/actions/run")
    @EolentOperation("jobsJobsRun", idempotent = true)
    @ApiResponse(
        responseCode = "409",
        description = "Problem details",
        content = [Content(mediaType = PROBLEM_JSON, schema = Schema(ref = PROBLEM_REF))],
    )
    @ResponseStatus(HttpStatus.ACCEPTED)
    public fun run(
        @PathVariable jobName: String,
        request: HttpServletRequest,
    ): JobRunResponse = show(service.run(jobName, host = false, key = request.getHeader(IDEMPOTENCY_KEY)))

    // Queued jobs are always of a tenant, so the host has nothing to run again (hub spec/jobs.md section 9).
    @PostMapping("/api/v1/jobs/{jobName}/actions/retry-failed")
    @EolentOperation("jobsJobsRetryFailed")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public fun retryFailed(
        @PathVariable jobName: String,
    ): JobRetryFailedResponse = JobRetryFailedResponse(service.retryFailed(jobName))

    @PostMapping("/api/v1/job-runs/{jobRunId}/actions/retry")
    @EolentOperation("jobsJobRunsRetry")
    @ApiResponse(
        responseCode = "409",
        description = "Problem details",
        content = [Content(mediaType = PROBLEM_JSON, schema = Schema(ref = PROBLEM_REF))],
    )
    @ResponseStatus(HttpStatus.ACCEPTED)
    public fun retry(
        @PathVariable jobRunId: String,
    ): JobRunResponse = show(service.retry(id(jobRunId)))

    // The host's run takes no Idempotency-Key, as the description of the platform says (a host operator starts a host job by hand).
    @PostMapping("/api/v1/host-jobs/{jobName}/actions/run")
    @EolentOperation("jobsHostJobsRun")
    @ApiResponse(
        responseCode = "409",
        description = "Problem details",
        content = [Content(mediaType = PROBLEM_JSON, schema = Schema(ref = PROBLEM_REF))],
    )
    @ResponseStatus(HttpStatus.ACCEPTED)
    public fun runHost(
        @PathVariable jobName: String,
    ): JobRunResponse = show(service.run(jobName, host = true, key = null))

    /**
     * Pauses the job's schedule in the tenant: no new occurrence is claimed until it is resumed. A run already queued or
     * waiting for its retry goes on, and a person holding the run permission may still start the job by hand.
     */
    @PostMapping("/api/v1/jobs/{jobName}/actions/pause")
    @EolentOperation("jobsJobsPause")
    public fun pause(
        @PathVariable jobName: String,
    ): JobResponse = show(service.setPaused(jobName, host = false, paused = true))

    @PostMapping("/api/v1/jobs/{jobName}/actions/resume")
    @EolentOperation("jobsJobsResume")
    public fun resume(
        @PathVariable jobName: String,
    ): JobResponse = show(service.setPaused(jobName, host = false, paused = false))

    @PostMapping("/api/v1/host-jobs/{jobName}/actions/pause")
    @EolentOperation("jobsHostJobsPause")
    public fun pauseHost(
        @PathVariable jobName: String,
    ): JobResponse = show(service.setPaused(jobName, host = true, paused = true))

    @PostMapping("/api/v1/host-jobs/{jobName}/actions/resume")
    @EolentOperation("jobsHostJobsResume")
    public fun resumeHost(
        @PathVariable jobName: String,
    ): JobResponse = show(service.setPaused(jobName, host = true, paused = false))

    @GetMapping("/api/v1/job-runs")
    @EolentOperation("jobsJobRunsList")
    @EolentList(
        filters = [ListFilter("job"), ListFilter("status"), ListFilter("scheduledAt", ListFilterType.DATE_TIME, range = true)],
        sortable = ["scheduledAt"],
        defaultSort = "-scheduledAt",
    )
    public fun runs(request: ListRequest): ListPage<JobRunResponse> = runs(request, host = false)

    @GetMapping("/api/v1/host-job-runs")
    @EolentOperation("jobsHostJobRunsList")
    @EolentList(
        filters = [ListFilter("job"), ListFilter("status"), ListFilter("scheduledAt", ListFilterType.DATE_TIME, range = true)],
        sortable = ["scheduledAt"],
        defaultSort = "-scheduledAt",
    )
    public fun hostRuns(request: ListRequest): ListPage<JobRunResponse> = runs(request, host = true)

    @GetMapping("/api/v1/job-runs/{jobRunId}")
    @EolentOperation("jobsJobRunsGet")
    public fun run(
        @PathVariable jobRunId: String,
    ): JobRunResponse = show(service.getRun(id(jobRunId), host = false) ?: throw NotFoundException())

    @GetMapping("/api/v1/host-job-runs/{hostJobRunId}")
    @EolentOperation("jobsHostJobRunsGet")
    public fun hostRun(
        @PathVariable hostJobRunId: String,
    ): JobRunResponse = show(service.getRun(id(hostJobRunId), host = true) ?: throw NotFoundException())

    @GetMapping("/api/v1/holidays")
    @EolentOperation("jobsHolidaysList")
    public fun holidays(): HolidayListResponse = HolidayListResponse(service.holidays().map(::show), null)

    @PostMapping("/api/v1/holidays")
    @EolentOperation("jobsHolidaysCreate")
    @ResponseStatus(HttpStatus.CREATED)
    public fun addHoliday(
        @RequestBody body: CreateHolidayBody,
        response: HttpServletResponse,
    ): HolidayResponse {
        val holiday = service.addHoliday(NewHoliday(body.date, body.calendar, body.kind))
        response.setHeader("Location", "/api/v1/holidays/${holiday.id}")
        return show(holiday)
    }

    @DeleteMapping("/api/v1/holidays/{holidayId}")
    @EolentOperation("jobsHolidaysDelete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun removeHoliday(
        @PathVariable holidayId: String,
    ) {
        service.removeHoliday(id(holidayId))
    }

    private fun runs(
        request: ListRequest,
        host: Boolean,
    ): ListPage<JobRunResponse> {
        val sort = request.sort.singleOrNull()
        if (sort == null || sort.property != "scheduledAt" || !sort.descending) throw invalid("sort")
        val statuses =
            request.equal["status"]
                .orEmpty()
                .map { JobRunStatus.fromWireName(it.toString()) ?: throw invalid("filter[status]") }
                .toSet()
        var filter =
            RunFilter(
                jobs =
                    request.equal["job"]
                        .orEmpty()
                        .map { it.toString() }
                        .toSet(),
                statuses = statuses,
            )
        for (range in request.ranges.filter { it.property == "scheduledAt" }) {
            val at = range.value as? Instant ?: Instant.parse(range.value.toString())
            filter =
                when (range.operator) {
                    "gte", "gt" -> filter.copy(from = at, fromInclusive = range.operator == "gte")
                    else -> filter.copy(to = at, toInclusive = range.operator == "lte")
                }
        }
        request.equal["scheduledAt"]?.singleOrNull()?.let { value ->
            val at = value as? Instant ?: Instant.parse(value.toString())
            filter = filter.copy(from = at, to = at)
        }
        val after = request.after.takeIf { it.isNotEmpty() }?.let(::position)
        val page = service.runs(host, filter, request.limit, after)
        return cursors.page(page.items.map(::show), request, page.hasMore, { listOf(it.scheduledAt.toString(), it.id.toString()) })
    }

    private companion object {
        const val IDEMPOTENCY_KEY = "Idempotency-Key"
        const val PROBLEM_JSON = "application/problem+json"
        const val PROBLEM_REF = "#/components/schemas/Problem"
    }
}

private fun show(view: JobView): JobResponse =
    JobResponse(
        name = view.job.name,
        displayName = view.job.displayName,
        description = view.job.description,
        tenancy = view.job.tenancy.wireName,
        schedule = view.job.schedule?.let { JobScheduleResponse(it.cron, it.timeZone, it.calendar) },
        nextOccurrenceAt = view.nextOccurrenceAt,
        paused = view.paused,
        canBeStarted = view.canBeStarted,
        queue = view.job.queue.takeIf { it },
        canRetry = view.canRetry.takeIf { it },
    )

private fun show(run: JobRunRecord): JobRunResponse =
    JobRunResponse(
        id = run.id,
        job = run.job,
        tenantId = run.tenantId,
        scheduledAt = run.scheduledAt,
        trigger = run.trigger.wireName,
        startedBy = run.startedBy?.let { JobStartedByResponse(it.type, it.id) },
        status = run.status.wireName,
        attempt = run.attempt,
        startedAt = run.startedAt,
        finishedAt = run.finishedAt,
        nextAttemptAt = run.nextAttemptAt,
        error = run.error,
        traceparent = run.traceparent,
        key = run.key,
    )

private fun show(holiday: Holiday): HolidayResponse =
    HolidayResponse(holiday.id, holiday.date.toString(), holiday.calendar, holiday.kind.name.lowercase(), holiday.createdAt)

private fun position(values: List<String>): RunPosition {
    val parsed =
        values.takeIf { it.size == 2 }?.let { (at, id) ->
            runCatching { RunPosition(Instant.parse(at), UUID.fromString(id)) }.getOrNull()
        }
    return parsed ?: throw invalid("cursor")
}

// An id that is not a UUID names nothing: the same 404.
private fun id(text: String): UUID =
    try {
        UUID.fromString(text).takeIf { it.toString() == text.lowercase() } ?: throw NotFoundException()
    } catch (_: IllegalArgumentException) {
        throw NotFoundException()
    }

private fun invalid(name: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(name))
