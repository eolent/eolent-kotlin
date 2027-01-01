package com.eolentislabs.eolent.scheduler

import org.springframework.context.SmartLifecycle
import java.time.Duration

/**
 * Runs the [JobScheduler] in the application: a round every poll interval and the supervision of attempts every
 * second, each on a virtual thread of its own, like the outbox's dispatch loop. Stopping waits for neither: an attempt
 * that is cut off is taken over by another instance after its timeout.
 */
public class JobSchedulerLifecycle(
    private val scheduler: JobScheduler,
    private val pollInterval: Duration,
    private val superviseInterval: Duration = Duration.ofSeconds(1),
) : SmartLifecycle {
    private val logger: System.Logger = System.getLogger(JobSchedulerLifecycle::class.java.name)

    @Volatile private var running = false
    private val threads = mutableListOf<Thread>()

    override fun start() {
        running = true
        threads += Thread.ofVirtual().name("eolent-job-rounds").start { loop(pollInterval, scheduler::round, scheduler::awaitWork) }
        threads +=
            Thread.ofVirtual().name("eolent-job-supervision").start { loop(superviseInterval, scheduler::supervise) { Thread.sleep(it) } }
    }

    override fun stop() {
        running = false
        threads.forEach(Thread::interrupt)
        threads.clear()
    }

    override fun isRunning(): Boolean = running

    // The rounds start after the web server and the outbox, and stop before them.
    override fun getPhase(): Int = Int.MAX_VALUE - PHASE_OFFSET

    @Suppress("TooGenericExceptionCaught")
    private fun loop(
        interval: Duration,
        step: () -> Unit,
        pause: (Duration) -> Unit,
    ) {
        while (running) {
            try {
                step()
            } catch (exception: RuntimeException) {
                logger.log(System.Logger.Level.ERROR, "A scheduler step failed; it runs again after $interval", exception)
            }
            try {
                pause(interval)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private companion object {
        const val PHASE_OFFSET = 2048
    }
}
