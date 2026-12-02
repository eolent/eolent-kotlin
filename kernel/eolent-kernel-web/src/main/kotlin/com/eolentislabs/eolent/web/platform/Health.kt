package com.eolentislabs.eolent.web.platform

import io.swagger.v3.oas.annotations.Hidden
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One condition the application needs before it takes traffic, for example a database that answers. The data layer and
 * the modules provide them. A check blocks; it runs on a virtual thread, within a time limit.
 */
public fun interface ReadinessCheck {
    /** Null when ready; otherwise a reason from [ReadinessReasons.ALL]. Any other value is reported as [ReadinessReasons.NOT_READY]. */
    public fun check(): String?
}

/** The closed list of reasons `/health/ready` gives: nothing else of a failed check leaves the host. */
public object ReadinessReasons {
    public const val NOT_READY: String = "not_ready"
    public const val DATABASE_UNAVAILABLE: String = "database_unavailable"
    public const val MIGRATIONS_PENDING: String = "migrations_pending"
    public val ALL: Set<String> = setOf(NOT_READY, DATABASE_UNAVAILABLE, MIGRATIONS_PENDING)
}

/** How long the answer of `/health/ready` is kept: an anonymous caller does not make a check run per request. */
private val DEFAULT_CACHE: Duration = Duration.ofSeconds(2)

/** The longest a readiness check may run: a database that accepts a connection and then stalls gives a 503, not a hang. */
private val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(5)

/**
 * The health of a host: `GET /health/live` (the process answers: 200) and `GET /health/ready` (every [ReadinessCheck]
 * is satisfied: 200, otherwise 503 with the reasons). They are infrastructure, outside `/api/v1`: no authentication, no
 * tenant, no manifest entry and no path in the description. The answer of `/health/ready` is kept for a moment, so an
 * anonymous caller cannot make the host open a database connection per request.
 */
@Hidden
@RestController
public class HealthController(
    private val checks: List<ReadinessCheck>,
    private val clock: Clock,
    private val cacheDuration: Duration = DEFAULT_CACHE,
    private val timeout: Duration = DEFAULT_TIMEOUT,
) {
    private val log: System.Logger = System.getLogger(HealthController::class.java.name)
    private var current: CompletableFuture<Set<String>>? = null
    private var expires: Instant = Instant.MIN

    @GetMapping("/health/live")
    public fun live(response: HttpServletResponse): Map<String, String> {
        response.setHeader("Cache-Control", "no-store")
        return mapOf("status" to "live")
    }

    @GetMapping("/health/ready")
    public fun ready(response: HttpServletResponse): ResponseEntity<Map<String, Any>> {
        response.setHeader("Cache-Control", "no-store")
        val reasons = pending().get()
        return if (reasons.isEmpty()) {
            ResponseEntity.ok(mapOf("status" to "ready"))
        } else {
            ResponseEntity.status(UNAVAILABLE).body(mapOf("status" to "not_ready", "reasons" to reasons.sorted()))
        }
    }

    // One run at a time, and its answer is shared for cacheDuration.
    @Synchronized
    private fun pending(): CompletableFuture<Set<String>> {
        val now = clock.instant()
        val running = current
        if (running == null || (running.isDone && now >= expires)) {
            current = CompletableFuture.supplyAsync({ run() }, { Thread.ofVirtual().start(it) })
            expires = now + cacheDuration
        }
        return current!!
    }

    // Each check within the time limit; one that throws, times out or answers outside the list counts as "not ready".
    @Suppress("TooGenericExceptionCaught")
    private fun run(): Set<String> =
        checks
            .mapNotNull { check ->
                try {
                    CompletableFuture
                        .supplyAsync({ check.check() }, { Thread.ofVirtual().start(it) })
                        .get(timeout.toMillis(), TimeUnit.MILLISECONDS)
                        ?.let { if (it in ReadinessReasons.ALL) it else ReadinessReasons.NOT_READY }
                } catch (exception: TimeoutException) {
                    log.log(System.Logger.Level.WARNING, "A readiness check did not answer within $timeout", exception)
                    ReadinessReasons.NOT_READY
                } catch (exception: ExecutionException) {
                    log.log(System.Logger.Level.WARNING, "A readiness check failed", exception.cause ?: exception)
                    ReadinessReasons.NOT_READY
                } catch (exception: RuntimeException) {
                    log.log(System.Logger.Level.WARNING, "A readiness check failed", exception)
                    ReadinessReasons.NOT_READY
                }
            }.toSet()

    private companion object {
        const val UNAVAILABLE = 503
    }
}
