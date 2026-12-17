package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.GroupSightingStore
import com.eolentislabs.eolent.identity.application.Sighting
import com.eolentislabs.eolent.identity.application.SightingUpdate
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The recorder's flush: a report read right after it sees every update queued before it. */
class GroupMappingRecorderServiceTest {
    // A store whose first write waits until the test lets it go, so the background thread holds a batch it took.
    private class HeldStore : GroupSightingStore {
        val taken = CountDownLatch(1)
        val release = CountDownLatch(1)
        val written = CopyOnWriteArrayList<String>()

        override fun upsert(
            updates: List<SightingUpdate>,
            now: Instant,
        ) {
            taken.countDown()
            release.await(10, TimeUnit.SECONDS)
            updates.forEach { written.add(it.name) }
        }

        override fun list(): List<Sighting> = emptyList()

        override fun ensureSince(now: Instant): Instant = now

        override fun prune(cutoff: Instant): Int = 0
    }

    @Test
    fun `flush waits for a batch the background thread already took`() {
        val store = HeldStore()
        val recorder = GroupMappingRecorderService(store, Clock.systemUTC())
        recorder.start()
        try {
            recorder.recordToken(listOf("first"))
            assertTrue(store.taken.await(10, TimeUnit.SECONDS), "the background thread took the batch")
            val flushed = CountDownLatch(1)
            Thread.ofVirtual().start {
                recorder.flush()
                flushed.countDown()
            }
            assertEquals(false, flushed.await(200, TimeUnit.MILLISECONDS), "flush returned while the batch was not written")
            store.release.countDown()
            assertTrue(flushed.await(5, TimeUnit.SECONDS), "flush returned once the batch was written")
            assertEquals(listOf("first"), store.written.toList())
        } finally {
            store.release.countDown()
            recorder.stop()
        }
    }
}
