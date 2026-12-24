package com.eolentislabs.eolent.mail.infrastructure

import org.springframework.context.SmartLifecycle
import java.time.Duration

/** Runs the dispatcher's rounds on a virtual thread, every [interval]. */
public class MailDispatcherLifecycle(
    private val round: () -> Unit,
    private val interval: Duration = Duration.ofSeconds(1),
) : SmartLifecycle {
    private val logger = System.getLogger(MailDispatcherLifecycle::class.java.name)

    @Volatile private var thread: Thread? = null

    // Set before the thread starts: the loop must not read a thread that start() has not yet stored.
    @Volatile private var running = false

    override fun start() {
        if (running) return
        running = true
        thread =
            Thread.ofVirtual().name("eolent-mail-dispatcher").start {
                try {
                    loop()
                } finally {
                    // However the loop ends (stop, an interrupt from outside, an error), isRunning() tells the truth.
                    running = false
                }
            }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun loop() {
        while (running) {
            try {
                round()
            } catch (exception: Throwable) {
                // The type only: an exception's text may hold an address. Errors too: a round must not end the loop.
                logger.log(System.Logger.Level.ERROR, "A mail delivery round failed (${exception.javaClass.simpleName})")
            }
            try {
                Thread.sleep(interval)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = Int.MAX_VALUE - PHASE_OFFSET

    private companion object {
        const val PHASE_OFFSET = 2048
    }
}
