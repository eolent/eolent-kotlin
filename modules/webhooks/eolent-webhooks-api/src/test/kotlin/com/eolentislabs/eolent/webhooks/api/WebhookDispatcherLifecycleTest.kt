package com.eolentislabs.eolent.webhooks.api

import com.eolentislabs.eolent.webhooks.infrastructure.WebhookDispatcherLifecycle
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebhookDispatcherLifecycleTest {
    @Test
    fun `a started lifecycle always runs rounds, however soon its thread starts`() {
        // The loop once read the thread that start() had not stored yet, and ended before its first round.
        repeat(ATTEMPTS) {
            val first = CountDownLatch(1)
            val lifecycle = WebhookDispatcherLifecycle({ first.countDown() }, Duration.ofMillis(50))
            lifecycle.start()
            try {
                assertTrue(first.await(5, TimeUnit.SECONDS), "no round ran after start")
                assertTrue(lifecycle.isRunning)
            } finally {
                lifecycle.stop()
            }
            assertFalse(lifecycle.isRunning)
        }
    }

    private companion object {
        const val ATTEMPTS = 200
    }
}
