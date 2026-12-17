package com.eolentislabs.eolent.files.infrastructure

import com.eolentislabs.eolent.files.application.FileRows
import com.eolentislabs.eolent.files.application.FileStore
import com.eolentislabs.eolent.files.application.FileStoreException
import com.eolentislabs.eolent.files.application.FilesOptions
import org.springframework.context.SmartLifecycle
import java.time.Clock

/**
 * Removes content that nobody can reach any more (spec/files.md section 4): that of a removed file, the keep time after
 * the recorded time of its removal, and that of an upload that failed, the same time after it was stored. Several
 * instances may run it at once.
 */
public class FileCleanup(
    private val rows: FileRows,
    private val store: FileStore,
    private val options: FilesOptions,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val logger = System.getLogger(FileCleanup::class.java.name)

    /** Runs one round and returns how many pieces of content were removed. */
    public fun run(): Int {
        val before = clock.instant() - options.keepRemoved
        val removed = removedFiles(before) + failedUploads(before)
        if (removed >
            0
        ) {
            logger.log(System.Logger.Level.INFO, "Removed $removed pieces of content of files that were removed or never added")
        }
        return removed
    }

    private fun removedFiles(before: java.time.Instant): Int {
        var removed = 0
        var failed = 0
        while (true) {
            // Content that could not be removed keeps its row and its place at the front of the order, so it is stepped over.
            val keys = rows.removedContent(before, failed, BATCH)
            if (keys.isEmpty()) return removed
            val gone = keys.filter { delete(it) }
            // The row goes after the content, so a stop in between repeats the removal, which is harmless.
            rows.forgetContent(gone)
            removed += gone.size
            failed += keys.size - gone.size
        }
    }

    private fun failedUploads(before: java.time.Instant): Int {
        if (!rows.knowsAnyContent()) {
            // A store with content and a database that knows none of it: more likely the wrong or a not yet restored
            // database than failed uploads alone. Removing would empty the store.
            if (store.list().any { it.storedAt < before }) {
                logger.log(
                    System.Logger.Level.WARNING,
                    "The store of the files holds content and the database knows none of it, so nothing was cleaned up: " +
                        "check that this application uses the right database",
                )
            }
            return 0
        }
        var removed = 0
        for (old in store
            .list()
            .filter { it.storedAt < before }
            .map { it.key }
            .chunked(BATCH)) {
            val known = rows.knownContent(old)
            removed += old.filter { it !in known }.count { delete(it) }
        }
        return removed
    }

    private fun delete(key: String): Boolean =
        try {
            store.delete(key)
            true
        } catch (exception: FileStoreException) {
            logger.log(System.Logger.Level.WARNING, "Content could not be removed from the store; the next round tries again", exception)
            false
        }

    private companion object {
        const val BATCH = 500
    }
}

/** Runs [FileCleanup] at start and then every [FilesOptions.cleanupInterval], on a virtual thread. */
public class FileCleanupLifecycle(
    private val cleanup: FileCleanup,
    private val store: FileStore,
    private val options: FilesOptions,
) : SmartLifecycle {
    private val logger = System.getLogger(FileCleanupLifecycle::class.java.name)

    @Volatile private var thread: Thread? = null

    @Volatile private var running = false

    override fun start() {
        if (running) return
        running = true
        // The store must be usable: a host that stores files without a folder stops here, with the reason.
        store.check()
        thread =
            Thread.ofVirtual().name("eolent-file-cleanup").start {
                while (running) {
                    try {
                        cleanup.run()
                    } catch (
                        @Suppress("TooGenericExceptionCaught") exception: RuntimeException,
                    ) {
                        // The database may be down or not migrated yet; cleaning is housekeeping, so the host keeps running.
                        logger.log(System.Logger.Level.WARNING, "The cleanup of the files failed; the next round tries again", exception)
                    }
                    try {
                        Thread.sleep(options.cleanupInterval)
                    } catch (_: InterruptedException) {
                        return@start
                    }
                }
            }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    override fun isRunning(): Boolean = running
}
