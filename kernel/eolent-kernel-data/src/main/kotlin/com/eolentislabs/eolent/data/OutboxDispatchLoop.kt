package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import org.springframework.context.SmartLifecycle
import java.time.Clock
import java.time.Duration

/**
 * Runs the rounds of the [OutboxDispatcher] on a virtual thread of its own, as system work (no tenant, no caller): a
 * round right after a commit wrote events ([OutboxSignal]), otherwise every [pollInterval], and pruning of delivered
 * events (and [alsoPrune]) every [pruneInterval]. A full batch is followed at once by the next round. A failing round (the database is
 * away) is logged and tried again after the poll interval.
 */
public class OutboxDispatchLoop(
    private val dispatcher: OutboxDispatcher,
    private val batchSize: Int,
    private val signal: OutboxSignal,
    private val pollInterval: Duration = Duration.ofSeconds(1),
    private val pruneInterval: Duration = Duration.ofHours(1),
    private val clock: Clock = Clock.systemUTC(),
    /** More housekeeping run with every pruning, for example the expired idempotency keys. */
    private val alsoPrune: () -> Unit = {},
) : SmartLifecycle {
    private val logger: System.Logger = System.getLogger(OutboxDispatchLoop::class.java.name)

    @Volatile private var thread: Thread? = null

    @Volatile private var running = false

    override fun start() {
        if (running) return
        running = true
        thread = Thread.ofVirtual().name("eolent-outbox-dispatch").start(::loop)
    }

    override fun stop() {
        running = false
        thread?.let {
            it.interrupt()
            it.join(STOP_WAIT.toMillis())
        }
        thread = null
    }

    override fun isRunning(): Boolean = running

    private fun loop() {
        var nextPrune = clock.instant()
        while (running) {
            try {
                if (!clock.instant().isBefore(nextPrune)) {
                    // Housekeeping never stands in the way of delivery: a failure is logged and tried at the next
                    // pruning, and the round goes on.
                    nextPrune = clock.instant() + pruneInterval
                    housekeeping()
                }
                if (dispatcher.dispatchDue() >= batchSize) continue
                signal.await(pollInterval.toMillis())
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                if (!running) return
                logger.log(System.Logger.Level.WARNING, "An outbox dispatch round failed; trying again", failure)
                if (!pause()) return
            }
        }
    }

    private fun housekeeping() {
        for (step in listOf(dispatcher::pruneDelivered, alsoPrune)) {
            try {
                val _ = step()
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                logger.log(System.Logger.Level.WARNING, "Outbox housekeeping failed; delivery goes on", failure)
            }
        }
    }

    private fun pause(): Boolean =
        try {
            Thread.sleep(pollInterval.toMillis())
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

    private companion object {
        val STOP_WAIT: Duration = Duration.ofSeconds(10)
    }
}
