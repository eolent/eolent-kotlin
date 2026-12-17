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

/**
 * The record a file belongs to. [type] is its audit resource type: the module in PascalCase, a dot and the entity
 * (`Contracts.Contract`).
 */
public data class FileOwner(
    val type: String,
    val id: String,
) {
    init {
        require(type.isNotBlank() && type.length <= FileLimits.OWNER) { "An owner type has 1 to ${FileLimits.OWNER} characters." }
        require(id.isNotBlank() && id.length <= FileLimits.OWNER) { "An owner id has 1 to ${FileLimits.OWNER} characters." }
    }

    public constructor(type: String, id: UUID) : this(type, id.toString())
}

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

/** A file to add: the name the client gave (cleaned and checked), the content, read once, and who adds it. */
public class FileUpload(
    public val name: String?,
    public val content: InputStream,
    public val addedByName: String? = null,
)

/** The order of a list of files. */
public enum class FileSort { CREATED_AT, NAME, SIZE }

/** A place in an order of files. */
public data class FilePosition(
    val id: UUID,
    val createdAt: Instant = Instant.EPOCH,
    val name: String = "",
    val size: Long = 0,
)

/** A page of the files of a record; the id decides between equal values. */
public data class FilePage(
    val sort: FileSort = FileSort.CREATED_AT,
    val descending: Boolean = true,
    val limit: Int = DEFAULT_LIMIT,
    val after: FilePosition? = null,
) {
    public companion object {
        /** The default page size. */
        public const val DEFAULT_LIMIT: Int = 50
    }
}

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
