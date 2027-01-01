package com.eolentislabs.eolent.web.platform

import io.swagger.v3.oas.annotations.Hidden
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.availability.ApplicationAvailability
import org.springframework.boot.availability.ReadinessState
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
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

    /** MongoDB, when the application uses it (`eolent-mongodb`), does not answer. */
    public const val MONGODB_UNREACHABLE: String = "mongodb_unreachable"
    public val ALL: Set<String> = setOf(NOT_READY, DATABASE_UNAVAILABLE, MIGRATIONS_PENDING, MONGODB_UNREACHABLE)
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
    private val attempts = ConcurrentHashMap<ReadinessCheck, CompletableFuture<String?>>()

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

    // One run at a time, and its answer is shared for cacheDuration from the moment it completes, so slow checks are
    // not run again for every request.
    @Synchronized
    private fun pending(): CompletableFuture<Set<String>> {
        val now = clock.instant()
        val running = current
        if (running == null || (running.isDone && now >= expires)) {
            expires = Instant.MAX
            val next = CompletableFuture.supplyAsync({ run() }, { Thread.ofVirtual().start(it) })
            next.whenComplete { _, _ -> completed() }
            current = next
        }
        return current!!
    }

    @Synchronized
    private fun completed() {
        expires = clock.instant() + cacheDuration
    }

    // At most one attempt of each check at a time: one that still runs from an earlier run (a check that hangs, a driver
    // with no socket timeout) is waited for again instead of started anew, so a hung check holds one thread, not one per
    // run. Runs are one at a time (pending), so no lock is needed here.
    private fun attempt(check: ReadinessCheck): CompletableFuture<String?> =
        attempts[check]?.takeUnless { it.isDone }
            ?: CompletableFuture.supplyAsync({ check.check() }, { Thread.ofVirtual().start(it) }).also { attempts[check] = it }

    // Every check started at once and waited for against one deadline, so a run takes about the time limit however many
    // checks stall. One that throws, times out or answers outside the list counts as "not ready".
    @Suppress("TooGenericExceptionCaught")
    private fun run(): Set<String> {
        val deadline = System.nanoTime() + timeout.toNanos()
        val started = checks.map(::attempt)
        return started
            .mapNotNull { future ->
                try {
                    future
                        .get(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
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
    }

    private companion object {
        const val UNAVAILABLE = 503
    }
}

/**
 * The application's databases answer: for every `DataSource` of the application, a connection from its pool that is valid
 * within two seconds. Ready only when all do; an application without one is not held back. Registered by the platform
 * auto-configuration.
 */
public class DatabaseReadiness(
    private val dataSources: () -> List<javax.sql.DataSource>,
) : ReadinessCheck {
    // The lookup is inside the try too: a failure to find the sources is "not ready" for the database, with its reason.
    @Suppress("TooGenericExceptionCaught")
    override fun check(): String? =
        try {
            ReadinessReasons.DATABASE_UNAVAILABLE.takeUnless { dataSources().all(::valid) }
        } catch (_: Exception) {
            ReadinessReasons.DATABASE_UNAVAILABLE
        }

    private fun valid(source: javax.sql.DataSource): Boolean = source.connection.use { it.isValid(VALID_SECONDS) }

    private companion object {
        const val VALID_SECONDS = 2
    }
}

/**
 * The host has finished starting: Spring Boot calls every `ApplicationRunner` and `CommandLineRunner` (the seeds of the
 * identity and tenants modules, the first administrators, the jobs' start) only after the web server already listens, and
 * flips its readiness state to `ACCEPTING_TRAFFIC` once they have all returned. Until then a request can meet a host
 * whose principals do not exist yet (a `403` for a user the seed is about to create), so `/health/ready` must not say
 * ready. The same state turns to `REFUSING_TRAFFIC` when the host starts to shut down. A host with no availability bean
 * is not held back. Registered by the platform auto-configuration.
 */
public class StartupReadiness(
    private val availability: () -> ApplicationAvailability?,
) : ReadinessCheck {
    override fun check(): String? =
        ReadinessReasons.NOT_READY.takeIf {
            availability()?.getReadinessState() == ReadinessState.REFUSING_TRAFFIC
        }
}
