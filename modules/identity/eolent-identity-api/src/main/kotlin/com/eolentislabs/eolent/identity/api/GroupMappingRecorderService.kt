package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.ExternalCheck
import com.eolentislabs.eolent.identity.application.ExternalScope
import com.eolentislabs.eolent.identity.application.GroupMappingRecorder
import com.eolentislabs.eolent.identity.application.GroupMappingReport
import com.eolentislabs.eolent.identity.application.GroupSightingStore
import com.eolentislabs.eolent.identity.application.SightingKinds
import com.eolentislabs.eolent.identity.application.SightingUpdate
import org.springframework.context.SmartLifecycle
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Records what tokens carried and what the external source answered, for the report of the mapping (hub
 * `spec/permissions.md` section 2, Checking the mapping). A request only puts a small update into a bounded queue: a
 * background thread writes the updates, so the report adds no latency to the token path. At most one update per name is
 * queued every five minutes per instance, so a count is a lower bound; the memory of recent names holds at most
 * [MAX_REMEMBERED] names and forgets the oldest first. A full queue drops the update. The rows nobody touched for 90 days
 * are dropped once an hour.
 */
public class GroupMappingRecorderService(
    private val store: GroupSightingStore,
    private val clock: Clock,
) : GroupMappingRecorder,
    SmartLifecycle {
    private val log: System.Logger = System.getLogger(GroupMappingRecorderService::class.java.name)
    private val queue = LinkedBlockingQueue<SightingUpdate>(QUEUE_SIZE)
    private val recent = ConcurrentHashMap<String, Instant>()

    // Updates queued or taken by a writer and not yet written (or dropped by a failed write), so [flush] can wait for a
    // batch the background thread already took off the queue.
    private val unwritten = AtomicInteger()

    @Volatile
    private var worker: Thread? = null

    override fun recordToken(groups: Collection<String>?) {
        if (groups == null) {
            offer(SightingKinds.NO_CLAIM, "", true)
            return
        }
        groups
            .asSequence()
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_GROUPS_PER_TOKEN)
            .forEach { offer(SightingKinds.GROUP, it.take(SightingKinds.MAX_NAME), true) }
    }

    override fun recordExternal(
        scope: ExternalScope,
        check: ExternalCheck,
        allowed: Boolean,
    ) {
        offer(SightingKinds.EXTERNAL, GroupMappingReport.externalKey(scope, check.resource, check.verb), allowed)
    }

    // Queues one update unless the same one was queued in the last five minutes by this instance.
    private fun offer(
        kind: String,
        name: String,
        seen: Boolean,
    ) {
        val now = clock.instant()
        val key = "$kind\n${if (seen) 1 else 0}\n$name"
        val last = recent[key]
        if (last != null && Duration.between(last, now) < THROTTLE) return
        if (recent.size >= MAX_REMEMBERED) {
            recent.entries
                .sortedBy { it.value }
                .take(MAX_REMEMBERED / 2)
                .forEach { recent.remove(it.key) }
        }
        recent[key] = now
        // Counted before the worker can see it, so its write never takes the count below the updates still unwritten.
        unwritten.incrementAndGet()
        if (!queue.offer(SightingUpdate(kind, name, 1, seen))) unwritten.decrementAndGet()
    }

    /** Forgets which names were queued recently, so the next token of each is recorded again; for tests. */
    public fun forgetRecent() {
        recent.clear()
    }

    /**
     * Writes whatever is queued now, and waits (at most [FLUSH_WAIT]) for a batch the background thread already took off
     * the queue; for tests and for a clean stop. Without the wait, a report read right after could miss part of a token.
     */
    public fun flush() {
        val batch = mutableListOf<SightingUpdate>()
        queue.drainTo(batch)
        if (batch.isNotEmpty()) write(batch)
        val deadline = System.nanoTime() + FLUSH_WAIT.toNanos()
        try {
            while (unwritten.get() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(FLUSH_POLL_MILLIS)
            }
        } catch (_: InterruptedException) {
            // The caller is being stopped: keep its interrupt and stop waiting.
            Thread.currentThread().interrupt()
            return
        }
        val left = unwritten.get()
        if (left > 0) {
            log.log(System.Logger.Level.WARNING, "$left updates for the report of the mapping were still not written after $FLUSH_WAIT.")
        }
    }

    // Bookkeeping never fails a request and never stops the worker, so any failure is logged and the batch is dropped.
    @Suppress("TooGenericExceptionCaught")
    private fun write(batch: List<SightingUpdate>) {
        try {
            val now = clock.instant()
            store.ensureSince(now)
            store.upsert(batch, now)
        } catch (failure: RuntimeException) {
            log.log(System.Logger.Level.WARNING, "${batch.size} updates for the report of the mapping were not recorded.", failure)
        } finally {
            unwritten.addAndGet(-batch.size)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun prune() {
        try {
            store.prune(clock.instant() - GroupMappingReport.WINDOW)
        } catch (failure: RuntimeException) {
            log.log(System.Logger.Level.WARNING, "The old rows of the report of the mapping could not be dropped.", failure)
        }
    }

    private fun loop() {
        var nextPrune = Instant.MIN
        try {
            while (!Thread.currentThread().isInterrupted) {
                val first = queue.poll(POLL_SECONDS, TimeUnit.SECONDS)
                if (first != null) {
                    val batch = mutableListOf(first)
                    queue.drainTo(batch, BATCH - 1)
                    write(batch)
                }
                if (clock.instant() >= nextPrune) {
                    nextPrune = clock.instant() + PRUNE_EVERY
                    prune()
                }
            }
        } catch (_: InterruptedException) {
            // The host is stopping: what is still queued is bookkeeping and is dropped.
        }
    }

    override fun start() {
        if (worker != null) return
        worker = Thread.ofVirtual().name("eolent-group-mapping-recorder").start(::loop)
    }

    override fun stop() {
        worker?.interrupt()
        worker = null
    }

    override fun isRunning(): Boolean = worker != null

    private companion object {
        const val QUEUE_SIZE = 1000
        const val MAX_REMEMBERED = 1000
        const val MAX_GROUPS_PER_TOKEN = 200
        const val BATCH = 100
        const val POLL_SECONDS = 5L
        val THROTTLE: Duration = Duration.ofMinutes(5)
        val PRUNE_EVERY: Duration = Duration.ofHours(1)
        val FLUSH_WAIT: Duration = Duration.ofSeconds(5)
        const val FLUSH_POLL_MILLIS = 10L
    }
}
