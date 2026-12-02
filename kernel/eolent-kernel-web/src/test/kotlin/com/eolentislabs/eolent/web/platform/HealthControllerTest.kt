package com.eolentislabs.eolent.web.platform

import org.springframework.mock.web.MockHttpServletResponse
import java.time.Clock
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HealthControllerTest {
    @Test
    fun `stalled checks are waited for together, not one after another`() {
        val stalled = List(3) { ReadinessCheck { Thread.sleep(5_000).let { null } } }
        val health = HealthController(stalled, Clock.systemUTC(), timeout = Duration.ofMillis(300))
        val started = System.nanoTime()
        val answer = health.ready(MockHttpServletResponse())
        val took = Duration.ofNanos(System.nanoTime() - started)
        assertEquals(503, answer.statusCode.value())
        assertEquals(listOf(ReadinessReasons.NOT_READY), answer.body!!["reasons"])
        assertTrue(took < Duration.ofMillis(800), "three stalled checks took $took")
    }

    @Test
    fun `a check that hangs holds one attempt, not one per run`() {
        val attempts = AtomicInteger()
        val hung = ReadinessCheck { attempts.incrementAndGet().let { Thread.sleep(5_000) }.let { null } }
        val health = HealthController(listOf(hung), Clock.systemUTC(), cacheDuration = Duration.ZERO, timeout = Duration.ofMillis(50))
        repeat(3) { assertEquals(503, health.ready(MockHttpServletResponse()).statusCode.value()) }
        assertEquals(1, attempts.get(), "each run waits for the attempt still in flight")
    }

    @Test
    fun `a slow run is shared for the cache time counted from its end`() {
        val runs = AtomicInteger()
        val slow = ReadinessCheck { runs.incrementAndGet().let { Thread.sleep(150) }.let { null } }
        val health = HealthController(listOf(slow), Clock.systemUTC(), cacheDuration = Duration.ofMillis(100))
        repeat(3) { assertEquals(200, health.ready(MockHttpServletResponse()).statusCode.value()) }
        assertEquals(1, runs.get(), "a run longer than the cache time is still reused")
        assertEquals(
            "database_unavailable",
            (
                HealthController(
                    listOf(
                        ReadinessCheck {
                            "database_unavailable"
                        },
                    ),
                    Clock.systemUTC(),
                ).ready(MockHttpServletResponse()).body!!["reasons"] as List<*>
            ).single(),
        )
    }
}
