package com.eolentislabs.eolent.files.contracts

import com.eolentislabs.eolent.kernel.outbox.Outbox
import java.io.InputStream
import java.time.Instant
import java.util.UUID

/**
 * The record a file belongs to. [type] is its audit resource type: the module in PascalCase, a dot and the entity
 * (`Contracts.Contract`); [id] is the record's id.
 */
public data class FileOwner(
    val type: String,
    val id: String,
) {
    init {
        require(type.isNotBlank() && type.length <= MAX_LENGTH) { "An owner type has 1 to $MAX_LENGTH characters." }
        require(id.isNotBlank() && id.length <= MAX_LENGTH) { "An owner id has 1 to $MAX_LENGTH characters." }
    }

    /** Names a record whose id is a UUID. */
    public constructor(type: String, id: UUID) : this(type, id.toString())

    public companion object {
        /** The longest owner type and owner id. */
        public const val MAX_LENGTH: Int = 200
    }
}

/** A file of a record, as another module sees it. The storage key and the checksum are never part of it. */
public data class RecordFile(
    val id: UUID,
    /** The audit resource type of the record. */
    val ownerType: String,
    /** The id of the record. */
    val ownerId: String,
    /** The cleaned name. */
    val name: String,
    /** The media type the content is served with. */
    val contentType: String,
    /** The size in bytes. */
    val size: Long,
    val createdAt: Instant,
    /** The person who added it, or null. */
    val createdBy: UUID?,
    /** That person's display name when it was added. */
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
public class OpenedRecordFile(
    public val file: RecordFile,
    public val content: InputStream,
) : AutoCloseable {
    override fun close(): Unit = content.close()
}

/**
 * The files of records, in the current tenant (spec/files.md). It checks the tenant and that a file belongs to the
 * record, and **not a permission**: code that acts for a signed-in person first reads the record with that person's
 * permissions. A file is never found by its id alone. Adding and removing join the caller's unit of work: nothing is
 * there until the caller commits.
 */
public interface RecordFileService {
    /** A page of the files of [owner]. */
    public fun list(
        owner: FileOwner,
        page: FilePage = FilePage(),
    ): List<RecordFile>

    /** How many files [owner] has. */
    public fun count(owner: FileOwner): Int

    /** The file [fileId] of [owner], or null. */
    public fun find(
        owner: FileOwner,
        fileId: UUID,
    ): RecordFile?

    /**
     * Checks and stores the content completely, then adds the file, its audit entry and `files.file.added` to the unit
     * of work that runs [outbox]. Content of a unit of work that never commits is cleaned up later.
     *
     * When this throws, the content is discarded: let the exception end the unit of work (roll it back). A caller that
     * catches it and commits anyway may keep a row whose content is gone.
     *
     * @throws com.eolentislabs.eolent.kernel.errors.ValidationException when the name, the type, the size or the content is refused.
     * @throws com.eolentislabs.eolent.kernel.errors.PlatformException with status 503 when the store or a scanner cannot answer.
     */
    public fun add(
        owner: FileOwner,
        upload: FileUpload,
        outbox: Outbox,
    ): RecordFile

    /** Removes a file in the caller's unit of work; false when the record has no such file. The content stays for seven days at least. */
    public fun remove(
        owner: FileOwner,
        fileId: UUID,
        outbox: Outbox,
    ): Boolean

    /**
     * Removes every file of a record in the caller's unit of work and returns how many. When the row of a record is
     * deleted through the unit of work this happens by itself; call it where rows are deleted by a query.
     */
    public fun removeAll(
        owner: FileOwner,
        outbox: Outbox,
    ): Int

    /**
     * Opens the content of a file, or returns null when the record has no such file. The opening is in the audit log, in
     * a transaction of its own, before this returns; when it cannot be recorded nothing is opened (503).
     */
    public fun open(
        owner: FileOwner,
        fileId: UUID,
    ): OpenedRecordFile?
}
