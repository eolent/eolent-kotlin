package com.eolentislabs.eolent.jobs.api

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private fun JsonNode.elements(): List<JsonNode> = (0 until size()).map { get(it) }

/** The operations of the jobs module (hub spec/jobs.md section 5) on a real database, with the scheduler running. */
@SpringBootTest(
    classes = [JobsTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.list.cursor-key=MhlCW2BmdALc7ipKb8csrO3FJX74BmMmS0+t+o1W92o=",
        "eolent.jobs.poll-interval=PT0.1S",
    ],
)
@AutoConfigureRestTestClient
class JobsApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val retention: com.eolentislabs.eolent.data.SoftDeleteRetention,
    ) {
        private val mapper = JsonMapper.builder().build()

        private class Answer(
            val status: Int,
            val body: JsonNode?,
        )

        @Test
        fun `the retention of deleted records is the setting, thirty days by default`() {
            assertEquals(30, retention.days())
        }

        @BeforeEach
        fun clear() {
            Seen.slowRelease.countDown()
            awaitUntil { (jdbc.queryForObject("select count(*) from eolent_job_active", Int::class.java) ?: 0) == 0 }
            jdbc.update("delete from eolent_job_run")
            jdbc.update("delete from eolent_job_holiday")
            jdbc.update("delete from eolent_outbox")
            Seen.lines.clear()
        }

        private fun call(
            method: String,
            path: String,
            caller: Caller = USER_A,
            key: String? = UUID.randomUUID().toString(),
            body: Any? = null,
        ): Answer {
            val spec =
                client
                    .method(
                        org.springframework.http.HttpMethod
                            .valueOf(method),
                    ).uri(path)
                    .headers {
                        it.setBearerAuth(tokens.issue(caller))
                        if (key != null && method == "POST" && path.contains("/actions/run")) it.set("Idempotency-Key", key)
                    }
            val result = (if (body != null) spec.body(body) else spec).exchange().returnResult(String::class.java)
            return Answer(result.status.value(), result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree))
        }

        private fun start(
            job: String,
            caller: Caller = USER_A,
            key: String = UUID.randomUUID().toString(),
            host: Boolean = false,
        ) = call("POST", "/api/v1/${if (host) "host-jobs" else "jobs"}/$job/actions/run", caller, key)

        private fun finished(
            id: String,
            caller: Caller = USER_A,
            host: Boolean = false,
        ): JsonNode {
            var run: JsonNode? = null
            awaitUntil {
                val answer = call("GET", "/api/v1/${if (host) "host-job-runs" else "job-runs"}/$id", caller)
                run = answer.body
                answer.status == 200 && answer.body!!.get("status").stringValue() in setOf("succeeded", "failed", "skipped")
            }
            return run!!
        }

        @Test
        fun `starting a job creates one run, the same key returns it, and the run is in its tenant with the system actor`() {
            val key = UUID.randomUUID().toString()
            val first = start("Widgets.Jobs.Touch", key = key)
            assertEquals(202, first.status, first.body.toString())
            val again = start("Widgets.Jobs.Touch", key = key)
            assertEquals(first.body!!.get("id"), again.body!!.get("id"))
            assertEquals("manual", first.body.get("trigger").stringValue())
            assertEquals(
                "user",
                first.body
                    .get("startedBy")
                    .get("type")
                    .stringValue(),
            )
            val run = finished(first.body.get("id").stringValue())
            assertEquals("succeeded", run.get("status").stringValue())
            assertEquals(TENANT_A.id.toString(), run.get("tenantId").stringValue())
            assertNotNull(run.get("traceparent"))
            val id = run.get("id").stringValue()
            assertEquals(listOf("Widgets.Jobs.Touch ${TENANT_A.id} 1 Widgets.Jobs.Touch $id"), Seen.lines.toList())
            val listed =
                call("GET", "/api/v1/job-runs")
                    .body!!
                    .get("items")
                    .elements()
                    .map { it.get("id").stringValue() }
            assertEquals(1, listed.count { it == id })
            // Starting by hand is audited as the action run on the job's schedule.
            val entry = jdbc.queryForObject("select json from eolent_outbox where type = 'audit.entry.recorded'", String::class.java)!!
            val data = mapper.readTree(entry).get("data")
            assertEquals("Widgets.Jobs.Touch", data.get("resource").get("id").stringValue())
            assertEquals("Jobs.JobSchedule", data.get("resource").get("type").stringValue())
        }

        @Test
        fun `the description lists as required only the properties of a run that are always written`() {
            val description = call("GET", "/openapi/v1.json").body!!
            val run =
                description
                    .at("/components/schemas/JobRunResponse")
                    .get("required")
                    .elements()
                    .map { it.stringValue() }
            assertEquals(listOf("attempt", "id", "job", "scheduledAt", "status", "trigger"), run.sorted())
            val job =
                description
                    .at("/components/schemas/JobResponse")
                    .get("required")
                    .elements()
                    .map { it.stringValue() }
            assertEquals(listOf("canBeStarted", "name", "paused", "tenancy"), job.sorted())
        }

        @Test
        fun `a start without an Idempotency-Key is 400, and one without the run permission 403`() {
            assertEquals(400, call("POST", "/api/v1/jobs/Widgets.Jobs.Touch/actions/run", key = null).status)
            val restricted = start("Widgets.Jobs.Restricted")
            assertEquals(403, restricted.status)
            assertEquals("Eolent.Forbidden", restricted.body!!.get("code").stringValue())
            // A job without a run permission cannot be started by anyone.
            assertEquals(403, start("Widgets.Jobs.Daily").status)
        }

        @Test
        fun `a job with a run in progress answers 409 AlreadyRunning, and another tenant is not blocked`() {
            Seen.slowRelease = CountDownLatch(1)
            val first = start("Widgets.Jobs.Slow")
            assertEquals(202, first.status)
            val second = start("Widgets.Jobs.Slow")
            assertEquals(409, second.status)
            assertEquals("Jobs.Runs.AlreadyRunning", second.body!!.get("code").stringValue())
            assertEquals(
                "Widgets.Jobs.Slow",
                second.body.get("job").stringValue(),
            )
            assertEquals(202, start("Widgets.Jobs.Slow", USER_B).status)
            Seen.slowRelease.countDown()
            finished(first.body!!.get("id").stringValue())
        }

        @Test
        fun `another tenant does not see a run, and its id answers like a nonexistent one`() {
            val id = start("Widgets.Jobs.Touch").body!!.get("id").stringValue()
            finished(id)
            assertFalse(
                call("GET", "/api/v1/job-runs", USER_B)
                    .body!!
                    .get("items")
                    .elements()
                    .any { it.get("id").stringValue() == id },
            )
            val other = call("GET", "/api/v1/job-runs/$id", USER_B)
            val missing = call("GET", "/api/v1/job-runs/${UUID.randomUUID()}", USER_B)
            assertEquals(404, other.status)
            assertEquals(missing.body!!.get("code"), other.body!!.get("code"))
        }

        @Test
        fun `host jobs and their runs are for host principals only`() {
            val started = start("Widgets.Jobs.HostTouch", OPERATOR, host = true)
            assertEquals(202, started.status, started.body.toString())
            val run = finished(started.body!!.get("id").stringValue(), OPERATOR, host = true)
            assertEquals("succeeded", run.get("status").stringValue())
            assertTrue(run.get("tenantId") == null || run.get("tenantId").isNull)
            assertFalse(
                call("GET", "/api/v1/jobs").body!!.get("items").elements().any {
                    it.get("name").stringValue() ==
                        "Widgets.Jobs.HostTouch"
                },
            )
            assertEquals(404, call("GET", "/api/v1/job-runs/${run.get("id").stringValue()}").status)
            assertEquals(404, start("Widgets.Jobs.HostTouch").status)
            assertEquals(403, call("GET", "/api/v1/host-job-runs").status)
            val hostJobs =
                call("GET", "/api/v1/host-jobs", OPERATOR)
                    .body!!
                    .get("items")
                    .elements()
                    .map { it.get("name").stringValue() }
            assertEquals(listOf("Jobs.Runs.Prune", "Jobs.SoftDelete.Purge", "Widgets.Jobs.HostTouch"), hostJobs)
        }

        @Test
        fun `a job that fails every attempt ends failed after maxAttempts and publishes its failure event`() {
            val id = start("Widgets.Jobs.Fail").body!!.get("id").stringValue()
            val run = finished(id)
            assertEquals("failed", run.get("status").stringValue())
            assertEquals(2, run.get("attempt").intValue())
            assertEquals("IllegalStateException: The bank did not answer.", run.get("error").stringValue())
            val event = jdbc.queryForObject("select json from eolent_outbox where type = 'jobs.run.failed'", String::class.java)!!
            val envelope = mapper.readTree(event)
            assertEquals(TENANT_A.id.toString(), envelope.get("tenantid").stringValue())
            assertEquals(id, envelope.get("data").get("jobRunId").stringValue())
            assertEquals(2, envelope.get("data").get("attempt").intValue())
        }

        @Test
        fun `the jobs list shows the tenant's jobs with their schedule, and pause and resume change it`() {
            val jobs = call("GET", "/api/v1/jobs").body!!.get("items").elements()
            assertEquals(
                listOf("Widgets.Jobs.Daily", "Widgets.Jobs.Fail", "Widgets.Jobs.Restricted", "Widgets.Jobs.Slow", "Widgets.Jobs.Touch"),
                jobs.map { it.get("name").stringValue() },
            )
            val daily = jobs.first()
            assertEquals("workingDays:CZ", daily.get("schedule").get("calendar").stringValue())
            assertNotNull(daily.get("nextOccurrenceAt").stringValue())
            assertFalse(daily.get("canBeStarted").booleanValue())
            assertTrue(jobs.single { it.get("name").stringValue() == "Widgets.Jobs.Touch" }.get("canBeStarted").booleanValue())
            val paused = call("POST", "/api/v1/jobs/Widgets.Jobs.Daily/actions/pause")
            assertEquals(200, paused.status, paused.body.toString())
            assertTrue(paused.body!!.get("paused").booleanValue())
            // Another tenant's schedule is not paused.
            assertFalse(
                call("GET", "/api/v1/jobs", USER_B)
                    .body!!
                    .get("items")
                    .elements()
                    .first()
                    .get("paused")
                    .booleanValue(),
            )
            assertFalse(call("POST", "/api/v1/jobs/Widgets.Jobs.Daily/actions/resume").body!!.get("paused").booleanValue())
            assertEquals(404, call("POST", "/api/v1/jobs/Widgets.Jobs.Nope/actions/pause").status)
        }

        @Test
        fun `a holiday override of one tenant is not seen by another, and a second one of the same day is 400`() {
            val body = mapOf("date" to "2027-12-30", "calendar" to "workingDays:CZ", "kind" to "add")
            val created = call("POST", "/api/v1/holidays", body = body)
            assertEquals(201, created.status, created.body.toString())
            val id = created.body!!.get("id").stringValue()
            assertTrue(
                call("GET", "/api/v1/holidays")
                    .body!!
                    .get("items")
                    .elements()
                    .any { it.get("id").stringValue() == id },
            )
            assertFalse(
                call("GET", "/api/v1/holidays", USER_B)
                    .body!!
                    .get("items")
                    .elements()
                    .any { it.get("id").stringValue() == id },
            )
            assertEquals(400, call("POST", "/api/v1/holidays", body = body).status)
            assertEquals(
                400,
                call("POST", "/api/v1/holidays", body = mapOf("date" to "2027-13-01", "calendar" to "nope", "kind" to "x")).status,
            )
            assertEquals(404, call("DELETE", "/api/v1/holidays/$id", USER_B).status)
            assertEquals(204, call("DELETE", "/api/v1/holidays/$id").status)
            assertEquals(404, call("DELETE", "/api/v1/holidays/$id").status)
        }

        private fun awaitUntil(condition: () -> Boolean) {
            val until = System.nanoTime() + 10_000_000_000L
            while (!condition()) {
                check(System.nanoTime() < until) { "The condition did not become true within 10 seconds." }
                Thread.sleep(20)
            }
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
