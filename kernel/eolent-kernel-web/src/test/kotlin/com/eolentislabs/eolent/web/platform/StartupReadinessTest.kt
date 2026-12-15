package com.eolentislabs.eolent.web.platform

import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.availability.ApplicationAvailability
import org.springframework.boot.availability.ApplicationAvailabilityBean
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.AvailabilityState
import org.springframework.boot.availability.LivenessState
import org.springframework.boot.availability.ReadinessState
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.mock.web.MockHttpServletResponse
import java.time.Clock
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StartupReadinessTest {
    private fun availability(readiness: ReadinessState): ApplicationAvailability =
        object : ApplicationAvailability {
            override fun <S : AvailabilityState> getState(
                stateType: Class<S>,
                defaultState: S,
            ): S = defaultState

            override fun <S : AvailabilityState> getState(stateType: Class<S>): S? = null

            override fun <S : AvailabilityState> getLastChangeEvent(stateType: Class<S>): AvailabilityChangeEvent<S>? = null

            override fun getLivenessState(): LivenessState = LivenessState.CORRECT

            override fun getReadinessState(): ReadinessState = readiness
        }

    @Test
    fun `a host that refuses traffic is not ready, one that accepts it is`() {
        assertEquals(ReadinessReasons.NOT_READY, StartupReadiness { availability(ReadinessState.REFUSING_TRAFFIC) }.check())
        assertNull(StartupReadiness { availability(ReadinessState.ACCEPTING_TRAFFIC) }.check())
    }

    @Test
    fun `a host with no availability bean is not held back`() {
        assertNull(StartupReadiness { null }.check())
    }

    // The runner stands for the identity seed: Spring Boot calls the runners after the web server listens and says ready
    // only after they have all returned, so /health/ready must be 503 while one runs (the conformance run saw a 403 for a
    // user the seed had not created yet) and 200 once the host takes traffic.
    @Test
    fun `readiness waits for the start-up runners`() {
        during = null
        val application = SpringApplication(RunnerConfig::class.java)
        application.setWebApplicationType(WebApplicationType.NONE)
        application.run().use { context ->
            assertEquals(503, during, "while a start-up runner was still running")
            val after =
                context
                    .getBean(HealthController::class.java)
                    .ready(MockHttpServletResponse())
                    .statusCode
                    .value()
            assertEquals(200, after, "once the host took traffic")
        }
    }

    @Configuration(proxyBeanMethods = false)
    internal open class RunnerConfig {
        @Bean
        open fun springBootApplicationAvailability(): ApplicationAvailabilityBean = ApplicationAvailabilityBean()

        @Bean
        open fun health(availability: ObjectProvider<ApplicationAvailability>): HealthController =
            HealthController(
                listOf(StartupReadiness { availability.ifAvailable }),
                Clock.systemUTC(),
                cacheDuration = Duration.ZERO,
            )

        @Bean
        open fun seed(health: HealthController): ApplicationRunner =
            ApplicationRunner { during = health.ready(MockHttpServletResponse()).statusCode.value() }
    }

    private companion object {
        @Volatile var during: Int? = null
    }
}
