package com.eolentislabs.eolent.kafka

import org.springframework.context.SmartLifecycle
import java.time.Clock
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Removes, every hour, the claims older than the window and the failed messages older than ended runs are kept (their
 * entry is gone then). A waiting message is never removed.
 */
internal class KafkaPruner(
    private val store: JdbcKafkaStore,
    private val window: Duration,
    private val runRetention: Duration,
    private val clock: Clock,
) : SmartLifecycle {
    private val logger: System.Logger = System.getLogger(KafkaPruner::class.java.name)
    private var timer: ScheduledExecutorService? = null

    fun prune() {
        val now = clock.instant()
        store.prune(now - window, now - runRetention)
    }

    override fun start() {
        if (timer != null) return
        timer =
            Executors
                .newSingleThreadScheduledExecutor(
                    Thread
                        .ofPlatform()
                        .name("eolent-kafka-pruner")
                        .daemon(true)
                        .factory(),
                ).also {
                    it.scheduleWithFixedDelay(::pruneQuietly, PERIOD_MINUTES, PERIOD_MINUTES, TimeUnit.MINUTES)
                }
    }

    override fun stop() {
        timer?.shutdownNow()
        timer = null
    }

    override fun isRunning(): Boolean = timer != null

    @Suppress("TooGenericExceptionCaught")
    private fun pruneQuietly() {
        try {
            prune()
        } catch (failure: Exception) {
            logger.log(System.Logger.Level.WARNING, "The old rows of the Kafka module could not be removed", failure)
        }
    }

    private companion object {
        const val PERIOD_MINUTES = 60L
    }
}
