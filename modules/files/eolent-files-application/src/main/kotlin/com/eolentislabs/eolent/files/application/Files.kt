package com.eolentislabs.eolent.files.application

import java.io.InputStream
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The names of the module's settings. */
public object FileSettings {
    /** The largest file, in bytes. */
    public const val MAX_BYTES: String = "Files.Upload.MaxBytes"

    /** The allowed extensions, comma-separated. */
    public const val ALLOWED_TYPES: String = "Files.Upload.AllowedTypes"
}

/** The configuration of the module: where the content is, which no tenant and no setting can change. */
public data class FilesOptions(
    /** The folder of the content (`eolent.files.folder`), on a volume that is backed up with the database. Required outside development. */
    val folder: String? = null,
    /** How long content stays after its file was removed. Seven days, and never less. */
    val keepRemoved: Duration = SHORTEST_KEEP_REMOVED,
    /** How often the cleanup runs. */
    val cleanupInterval: Duration = Duration.ofDays(1),
) {
    init {
        require(keepRemoved >= SHORTEST_KEEP_REMOVED) {
            "keepRemoved must be at least 7 days: a backup is complete only because removed content is still in the store."
        }
        require(!cleanupInterval.isZero && !cleanupInterval.isNegative) { "cleanupInterval must be more than zero." }
    }

    public companion object {
        /** The shortest keep time (spec/files.md section 4). */
        public val SHORTEST_KEEP_REMOVED: Duration = Duration.ofDays(7)
    }
}

/** The record a file belongs to, as the files contract defines it. */
public typealias FileOwner = com.eolentislabs.eolent.files.contracts.FileOwner

/** A file to add, as the files contract defines it. */
public typealias FileUpload = com.eolentislabs.eolent.files.contracts.FileUpload

/** The order of a list of files, as the files contract defines it. */
public typealias FileSort = com.eolentislabs.eolent.files.contracts.FileSort

/** A place in an order of files, as the files contract defines it. */
public typealias FilePosition = com.eolentislabs.eolent.files.contracts.FilePosition

/** A page of the files of a record, as the files contract defines it. */
public typealias FilePage = com.eolentislabs.eolent.files.contracts.FilePage

/** An entity whose records have files: [ownerType] is its audit resource type, [idOf] the id of a record. */
public class RecordWithFiles(
    public val entityType: Class<*>,
    public val ownerType: String,
    public val idOf: (Any) -> UUID,
)

/** A file that belongs to a record of another module (spec/files.md). It never changes: it is added and removed. */
public data class StoredFile(
    val id: UUID,
    val tenantId: UUID,
    val ownerType: String,
    val ownerId: String,
    /** The name given at upload, cleaned by [FileNames.clean]. Data, never a path. */
    val name: String,
    /** The media type the content is served with, chosen from the extension. */
    val contentType: String,
    val size: Long,
    /** The SHA-256 of the content, lower-case hexadecimal. Never shown. */
    val checksum: String,
    /** Where the content is in the store. Never shown. */
    val storageKey: String,
    val createdAt: Instant,
    val createdBy: UUID?,
    val createdByName: String?,
)

/** An opened file. Close it: it holds the content open. */
public class OpenedFile(
    public val file: StoredFile,
    public val content: InputStream,
) : AutoCloseable {
    override fun close(): Unit = content.close()
}

/** Content in a store, and when it was stored. */
public data class StoredContent(
    val key: String,
    val storedAt: Instant,
)

/** The store failed. The message is for the log and never for a client. */
public class FileStoreException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Where content is. A failure of the store is [FileStoreException]; a failure to read the given content passes through. */
public interface FileStore {
    /** Throws with a message for the operator when the store cannot be used. */
    public fun check()

    /** Stores [content] under [key], completely and durably before it returns. */
    public fun write(
        key: String,
        content: InputStream,
    )

    /** Opens the content of [key], or null when there is none. */
    public fun openRead(key: String): InputStream?

    /** Removes the content of [key]; nothing happens when there is none. */
    public fun delete(key: String)

    /** All content of the store. */
    public fun list(): Sequence<StoredContent>
}

/**
 * A scanner of the deployment (an antivirus). Register one and every upload passes it after the content is stored and
 * before the file exists; each must accept. An exception means the scanner cannot answer: the upload then fails with 503.
 */
public fun interface FileScanner {
    /** Whether the content of [name] is acceptable. */
    public fun accepts(
        name: String,
        content: InputStream,
    ): Boolean
}

/** The rows of the files module. Writes join the caller's transaction (the unit of work). */
public interface FileRows {
    /** Locks the file's row until the caller's transaction ends; false when there is no such file. */
    public fun lock(
        tenantId: UUID,
        owner: FileOwner,
        id: UUID,
    ): Boolean

    public fun list(
        tenantId: UUID,
        owner: FileOwner,
        page: FilePage,
    ): List<StoredFile>

    public fun count(
        tenantId: UUID,
        owner: FileOwner,
    ): Int

    public fun find(
        tenantId: UUID,
        owner: FileOwner,
        id: UUID,
    ): StoredFile?

    public fun all(
        tenantId: UUID,
        owner: FileOwner,
    ): List<StoredFile>

    /** Inserts the row of the file and the row of its content. */
    public fun insert(file: StoredFile)

    /** Deletes the rows of [files] and records [at] as the time their content was removed. */
    public fun remove(
        files: List<StoredFile>,
        at: Instant,
    )

    /** The keys of content removed before [before], oldest first, skipping the first [skip]. */
    public fun removedContent(
        before: Instant,
        skip: Int,
        limit: Int,
    ): List<String>

    /** Forgets the content rows of [keys]. */
    public fun forgetContent(keys: Collection<String>)

    /** Whether the database knows any content at all. */
    public fun knowsAnyContent(): Boolean

    /** Which of [keys] the database knows. */
    public fun knownContent(keys: Collection<String>): Set<String>
}
