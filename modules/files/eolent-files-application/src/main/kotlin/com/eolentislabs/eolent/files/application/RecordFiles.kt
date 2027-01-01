package com.eolentislabs.eolent.files.application

import com.eolentislabs.eolent.files.contracts.OpenedRecordFile
import com.eolentislabs.eolent.files.contracts.RecordFile
import com.eolentislabs.eolent.files.contracts.RecordFileService
import com.eolentislabs.eolent.kernel.audit.AuditChange
import com.eolentislabs.eolent.kernel.audit.AuditEntryFactory
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.audit.OutboxWriter
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.BatchRollback
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Clock
import java.util.UUID

/** A file whose content is stored and whose row is not yet: [RecordFiles.add] joins it to a unit of work. */
public class PreparedFile internal constructor(
    internal val file: StoredFile,
) {
    /** The cleaned name of the file. */
    public val name: String get() = file.name

    /** The SHA-256 of its content, lower-case hexadecimal. */
    public val checksum: String get() = file.checksum
}

/**
 * The files of records, in the current tenant (spec/files.md). It checks the tenant and that a file belongs to the
 * record, and **not a permission**: code that acts for a signed-in person first reads the record with that person's
 * permissions. A file is never found by its id alone. Adding and removing join the caller's unit of work.
 */
@Suppress("LongParameterList", "TooManyFunctions")
public class RecordFiles(
    private val rows: FileRows,
    private val store: FileStore,
    private val scanners: List<FileScanner>,
    private val settings: Settings,
    private val audit: AuditTrail?,
    private val auditEntries: AuditEntryFactory?,
    private val auditWriter: OutboxWriter?,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val logger: System.Logger = System.getLogger(RecordFiles::class.java.name),
    private val publications: PublicImagePublications? = null,
) {
    /** A page of the files of [owner]. */
    public fun list(
        owner: FileOwner,
        page: FilePage,
    ): List<StoredFile> {
        require(page.limit >= 1) { "A page has at least one file." }
        return rows.list(TenantContext.requireTenantId(), owner, page)
    }

    /** How many files [owner] has. */
    public fun count(owner: FileOwner): Int = rows.count(TenantContext.requireTenantId(), owner)

    /** The file [id] of [owner], or null. */
    public fun find(
        owner: FileOwner,
        id: UUID,
    ): StoredFile? = rows.find(TenantContext.requireTenantId(), owner, id)

    /**
     * Checks and stores the content completely. The row, its audit entry and `files.file.added` follow in the caller's
     * unit of work with [add]; content of a unit of work that never commits is cleaned up later.
     */
    @Suppress("CyclomaticComplexMethod", "ThrowsCount")
    public fun prepare(
        owner: FileOwner,
        upload: FileUpload,
    ): PreparedFile {
        val tenantId = TenantContext.requireTenantId()
        val name = FileNames.clean(upload.name)
        if (name.isEmpty()) throw refused(PlatformErrors.Items.REQUIRED)
        if (name.length > FileLimits.NAME) throw refused(PlatformErrors.Items.TOO_LONG)
        val extension = FileNames.extension(name)
        if (extension !in FileTypes.parse(settings.string(FileSettings.ALLOWED_TYPES))) throw refused(TYPE_NOT_ALLOWED)
        val content = UploadStream.start(upload.content, settings.long(FileSettings.MAX_BYTES), FileTypes.HEADER_LENGTH)
        content.use {
            if (it.header.isEmpty()) throw refused(EMPTY)
            if (!FileTypes.matches(extension, it.header)) throw refused(CONTENT_MISMATCH)
            val key = StorageKeys.new(tenantId)
            store(key, name, it)
            // Inside a batch that keeps nothing (the check of an import) the content goes with the rows.
            BatchRollback.register { discard(key) }
            // A host operator in a tenant is a person too; an agent is not, and the audit entry names it.
            val person = TenantContext.currentCaller?.takeIf { caller -> caller.kind != PrincipalKind.AGENT }?.id
            return PreparedFile(
                StoredFile(
                    id = ids.next(),
                    tenantId = tenantId,
                    ownerType = owner.type,
                    ownerId = owner.id,
                    name = name,
                    contentType = FileTypes.mediaType(extension),
                    size = it.count,
                    checksum = it.checksum(),
                    storageKey = key,
                    createdAt = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS),
                    createdBy = person,
                    createdByName = if (person == null) null else cut(upload.addedByName),
                ),
            )
        }
    }

    /** Removes the content of a prepared file that will not be added (a repeated upload, a failed unit of work). */
    public fun discard(prepared: PreparedFile) {
        discard(prepared.file.storageKey)
    }

    /** Adds the prepared file, its audit entry and `files.file.added` to the unit of work that runs [outbox]. */
    public fun add(
        prepared: PreparedFile,
        outbox: Outbox,
    ): StoredFile {
        rows.insert(prepared.file)
        record(outbox, prepared.file, AuditKind.CREATE)
        return prepared.file
    }

    /**
     * Holds a file of [owner] in the caller's unit of work, so that it is not removed before that ends; false when the
     * record has no such file.
     */
    public fun lock(
        owner: FileOwner,
        id: UUID,
    ): Boolean = rows.lock(TenantContext.requireTenantId(), owner, id)

    /** Removes a file in the caller's unit of work; false when the record has no such file. The content stays for the keep time. */
    public fun remove(
        owner: FileOwner,
        id: UUID,
        outbox: Outbox,
    ): Boolean {
        val file = rows.find(TenantContext.requireTenantId(), owner, id) ?: return false
        remove(listOf(file), outbox)
        return true
    }

    /** Removes every file of a record in the caller's unit of work and returns how many. */
    public fun removeAll(
        owner: FileOwner,
        outbox: Outbox,
    ): Int {
        val files = rows.all(TenantContext.requireTenantId(), owner)
        if (files.isNotEmpty()) remove(files, outbox)
        return files.size
    }

    /**
     * Opens the content of a file, or returns null when the record has no such file. The opening is in the audit log, in a
     * transaction of its own, before this returns; when it cannot be recorded nothing is opened (503).
     */
    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    public fun open(
        owner: FileOwner,
        id: UUID,
    ): OpenedFile? {
        val file = find(owner, id) ?: return null
        val content =
            try {
                store.openRead(file.storageKey)
            } catch (exception: FileStoreException) {
                throw unavailable(exception)
            }
        if (content == null) {
            logger.log(
                System.Logger.Level.ERROR,
                "The content of file ${file.id} is not in the store although its row is there: " +
                    "restore the store from the backup that belongs to the database",
            )
            throw unavailable(null)
        }
        try {
            // Durable before the first byte leaves, and apart from the caller's unit of work: an opening happened
            // whether or not that commits.
            val factory =
                checkNotNull(auditEntries) { "Files are opened only where the audit log can record it: install the audit module." }
            checkNotNull(auditWriter).write(listOf(factory.createRead(RESOURCE_TYPE, file.id.toString(), file.tenantId)))
        } catch (exception: RuntimeException) {
            content.close()
            throw unavailable(exception)
        }
        return OpenedFile(file, content)
    }

    private fun remove(
        files: List<StoredFile>,
        outbox: Outbox,
    ) {
        rows.remove(files, clock.instant())
        // A publication ends with its file, in the same unit of work. After the rows: a publish that holds one of them
        // has committed by then, and its publication is found.
        publications?.end(files, outbox)
        files.forEach { record(outbox, it, AuditKind.DELETE) }
    }

    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    private fun store(
        key: String,
        name: String,
        content: UploadStream,
    ) {
        try {
            store.write(key, content)
            for (scanner in scanners) {
                if (!scan(scanner, key, name)) throw ModuleException(REJECTED)
            }
        } catch (exception: Exception) {
            discard(key)
            if (exception is FileStoreException) throw unavailable(exception)
            throw exception
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun scan(
        scanner: FileScanner,
        key: String,
        name: String,
    ): Boolean {
        val stored = store.openRead(key) ?: throw FileStoreException("Content that was just stored is not in the store.")
        return stored.use {
            try {
                scanner.accepts(name, it)
            } catch (exception: RuntimeException) {
                throw unavailable(exception)
            }
        }
    }

    // Best effort: what stays is content without a row, which the cleanup removes.
    private fun discard(key: String) {
        try {
            store.delete(key)
        } catch (exception: FileStoreException) {
            logger.log(
                System.Logger.Level.WARNING,
                "The content of a refused or failed upload could not be removed; the cleanup removes it later",
                exception,
            )
        }
    }

    private fun record(
        outbox: Outbox,
        file: StoredFile,
        kind: AuditKind,
    ) {
        val nodes = JsonNodeFactory.instance
        val values =
            listOf<Pair<String, JsonNode>>(
                "/name" to nodes.stringNode(file.name),
                "/contentType" to nodes.stringNode(file.contentType),
                "/size" to nodes.numberNode(file.size),
                "/ownerType" to nodes.stringNode(file.ownerType),
                "/ownerId" to nodes.stringNode(file.ownerId),
            )
        val changes =
            values.map { (path, value) ->
                if (kind == AuditKind.CREATE) AuditChange.created(path, value) else AuditChange.removed(path, value)
            }
        audit?.recordChange(outbox, "files", "StoredFile", kind, file.id.toString(), changes)
        outbox.publish(
            if (kind == AuditKind.CREATE) "files.file.added" else "files.file.removed",
            mapOf(
                "fileId" to file.id,
                "ownerType" to file.ownerType,
                "ownerId" to file.ownerId,
                "name" to file.name,
                "contentType" to file.contentType,
                "size" to file.size,
            ),
            file.id.toString(),
        )
    }

    private fun cut(name: String?): String? =
        if (name.isNullOrBlank()) {
            null
        } else if (name.length <=
            FileLimits.CREATED_BY_NAME
        ) {
            name
        } else {
            name.substring(0, FileLimits.CREATED_BY_NAME)
        }

    private fun refused(code: ErrorCode): ValidationException = ValidationException.of(code, ProblemLocation.Pointer(POINTER))

    private fun unavailable(cause: Throwable?): PlatformException = PlatformException(PlatformErrors.UNAVAILABLE, cause = cause)

    public companion object {
        /** The audit resource type of a file. */
        public const val RESOURCE_TYPE: String = "Files.StoredFile"

        private const val POINTER = "/file"
        private val TYPE_NOT_ALLOWED = ErrorCode("Files.Upload.TypeNotAllowed")
        private val EMPTY = ErrorCode("Files.Upload.Empty")
        private val CONTENT_MISMATCH = ErrorCode("Files.Upload.ContentMismatch")
        private val REJECTED = ErrorType(ErrorCode("Files.Upload.Rejected"), 422)
    }
}

/** The keys of content: the tenant and a random id, both 32 hexadecimal characters, with a slash between. */
public object StorageKeys {
    /** The length of a key. */
    public const val LENGTH: Int = 65

    /** A new key for content of [tenantId]. */
    public fun new(tenantId: UUID): String = tenantId.toString().replace("-", "") + "/" + UUID.randomUUID().toString().replace("-", "")

    /** The key of a tenant and a name that are both of our making, or null. */
    public fun of(
        tenant: String,
        name: String,
    ): String? = if (isPart(tenant) && isPart(name)) "$tenant/$name" else null

    /** The parts of a key; a key that is not of our making never becomes a path. */
    public fun split(key: String): Pair<String, String> {
        val parts = key.split('/')
        require(parts.size == 2 && isPart(parts[0]) && isPart(parts[1])) { "Not a storage key." }
        return parts[0] to parts[1]
    }

    private fun isPart(part: String): Boolean = part.length == PART_LENGTH && part.all { it in '0'..'9' || it in 'a'..'f' }
}

private const val PART_LENGTH = 32

/** The file as another module sees it: no storage key and no checksum. */
public fun StoredFile.toRecordFile(): RecordFile =
    RecordFile(id, ownerType, ownerId, name, contentType, size, createdAt, createdBy, createdByName)

/** The [RecordFileService] other modules use, over [RecordFiles]. */
public class RecordFilesService(
    private val files: RecordFiles,
) : RecordFileService {
    override fun list(
        owner: FileOwner,
        page: FilePage,
    ): List<RecordFile> = files.list(owner, page).map { it.toRecordFile() }

    override fun count(owner: FileOwner): Int = files.count(owner)

    override fun find(
        owner: FileOwner,
        fileId: UUID,
    ): RecordFile? = files.find(owner, fileId)?.toRecordFile()

    @Suppress("TooGenericExceptionCaught") // Whatever stops the row joining the unit of work leaves content with no owner.
    override fun add(
        owner: FileOwner,
        upload: FileUpload,
        outbox: Outbox,
    ): RecordFile {
        val prepared = files.prepare(owner, upload)
        try {
            return files.add(prepared, outbox).toRecordFile()
        } catch (failure: RuntimeException) {
            // The row did not join the unit of work: the content has no owner.
            files.discard(prepared)
            throw failure
        }
    }

    override fun remove(
        owner: FileOwner,
        fileId: UUID,
        outbox: Outbox,
    ): Boolean = files.remove(owner, fileId, outbox)

    override fun removeAll(
        owner: FileOwner,
        outbox: Outbox,
    ): Int = files.removeAll(owner, outbox)

    override fun open(
        owner: FileOwner,
        fileId: UUID,
    ): OpenedRecordFile? = files.open(owner, fileId)?.let { OpenedRecordFile(it.file.toRecordFile(), it.content) }
}
