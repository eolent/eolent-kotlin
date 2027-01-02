package com.eolentislabs.eolent.files.api

import com.eolentislabs.eolent.files.application.FileOwner
import com.eolentislabs.eolent.files.application.FilePage
import com.eolentislabs.eolent.files.application.FilePosition
import com.eolentislabs.eolent.files.application.FileSort
import com.eolentislabs.eolent.files.application.FileUpload
import com.eolentislabs.eolent.files.application.PublicImagePublications
import com.eolentislabs.eolent.files.application.RecordFiles
import com.eolentislabs.eolent.files.application.StoredFile
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyConflictException
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyKeys
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyRecord
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyResponse
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.page
import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.servlet.ServletException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.ContentDisposition
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** A file as the API shows it (hub `spec/files.md` section 5): never the checksum or where the content is. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public data class FileItem(
    val id: UUID,
    val name: String,
    val contentType: String,
    val size: Long,
    val createdAt: Instant,
    val updatedAt: Instant,
    val createdBy: UUID?,
    val createdByName: String?,
    /** The address of the published copy of a picture; absent for a file that is not published. */
    val publicUrl: String? = null,
) {
    internal companion object {
        fun of(
            file: StoredFile,
            publicUrl: String? = null,
        ) = FileItem(
            file.id,
            file.name,
            file.contentType,
            file.size,
            file.createdAt,
            file.createdAt,
            file.createdBy,
            file.createdByName,
            publicUrl,
        )
    }
}

/**
 * The operations on the files of a record (hub `spec/files.md` section 5), for the controller of the record's module:
 * its manifest declares the four operations and their permissions (Read lists and downloads, Update adds and removes),
 * its controller checks that the record exists and delegates here. `eolent attachments add` writes that controller.
 */
@Suppress("TooManyFunctions")
public class RecordFilesApi(
    private val files: RecordFiles,
    private val unitOfWork: UnitOfWork,
    private val cursors: ListCursors,
    private val idempotency: IdempotencyStore?,
    private val json: JsonMapper,
    private val publications: PublicImagePublications,
) {
    /** One page of the files of [owner]. */
    public fun list(
        owner: FileOwner,
        request: ListRequest,
    ): ListPage<FileItem> {
        val key = request.sort.first()
        val sort =
            when (key.property) {
                "name" -> FileSort.NAME
                "size" -> FileSort.SIZE
                else -> FileSort.CREATED_AT
            }
        val after = request.after.takeIf { it.isNotEmpty() }?.let { position(owner, it, sort) }
        // One more than the page, to know whether there is a next one.
        val found = files.list(owner, FilePage(sort, key.descending, request.limit + 1, after))
        val shown = found.take(request.limit)
        val addresses = publications.addresses(shown)
        val items = shown.map { FileItem.of(it, addresses[it.id]) }
        val total = if (request.includeTotal) files.count(owner).toLong() else null
        val place = { f: FileItem ->
            listOf(
                owner.id,
                when (sort) {
                    FileSort.NAME -> f.name
                    FileSort.SIZE -> f.size.toString()
                    FileSort.CREATED_AT -> f.createdAt.toString()
                },
                f.id.toString(),
            )
        }
        return cursors.page(items, request, found.size > request.limit, place, total)
    }

    /**
     * Adds the file of a `multipart/form-data` request (the part `file`) and writes the `201` answer, itself, so that a
     * repeated request with the same `Idempotency-Key` can be answered from the first without storing the content twice
     * (the key is bound to the name and the SHA-256 of the file, not to the framing of the message).
     */
    @Suppress("CyclomaticComplexMethod", "ThrowsCount")
    public fun upload(
        owner: FileOwner,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val key = idempotencyKey(request)
        val prepared = files.prepare(owner, readUpload(request))
        val subject = if (key == null) null else subject()
        val hash =
            IdempotencyKeys.requestHash(
                "POST",
                request.requestURI,
                null,
                (prepared.name + "\u0000" + prepared.checksum).toByteArray(StandardCharsets.UTF_8),
            )
        val store = idempotency
        if (key != null && subject != null && store != null) {
            val existing = store.find(subject, key)
            if (existing != null) {
                files.discard(prepared)
                return replay(store, subject, key, hash, existing, response)
            }
        }
        val added =
            try {
                unitOfWork.run { outbox ->
                    if (key != null && subject != null && store != null) store.claim(subject, key, hash)
                    files.add(prepared, outbox)
                }
            } catch (conflict: IdempotencyConflictException) {
                // Another request with the same key committed first: this one saved nothing and answers from it.
                files.discard(prepared)
                val winner = store?.let { s -> subject?.let { s.find(it, key!!) } } ?: throw unavailable(conflict)
                return replay(store, subject!!, key!!, hash, winner, response)
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: Exception,
            ) {
                files.discard(prepared)
                throw failure
            }
        val body = json.writeValueAsBytes(FileItem.of(added))
        val location = request.requestURI.trimEnd('/') + "/" + added.id + "/content"
        write(response, IdempotencyResponse(CREATED, JSON, location, null, body))
        if (key != null && subject != null && store != null) {
            try {
                store.complete(subject, key, IdempotencyResponse(CREATED, JSON, location, null, body))
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                // The work is committed and answered; the key then protects it only until its claim expires.
                System
                    .getLogger(
                        RecordFilesApi::class.java.name,
                    ).log(System.Logger.Level.WARNING, "The answer of an upload could not be stored", failure)
            }
        }
    }

    /** Writes the content of a file as a download that nothing renders or caches; the opening is audited first. */
    public fun download(
        owner: FileOwner,
        fileId: String,
        response: HttpServletResponse,
    ) {
        val opened = files.open(owner, parse(fileId)) ?: throw NotFoundException()
        opened.use {
            val file = it.file
            response.status = HttpServletResponse.SC_OK
            response.contentType = file.contentType
            response.setContentLengthLong(file.size)
            response.setHeader(
                "Content-Disposition",
                ContentDisposition
                    .attachment()
                    .filename(file.name, StandardCharsets.UTF_8)
                    .build()
                    .toString(),
            )
            response.setHeader("X-Content-Type-Options", "nosniff")
            response.setHeader("Content-Security-Policy", "default-src 'none'; sandbox")
            response.setHeader("Cache-Control", "private, no-store")
            it.content.copyTo(response.outputStream)
        }
    }

    /**
     * Publishes a copy of a picture of [owner] without metadata and returns the file with its address; a published file
     * keeps its address. The controller's permission is the record's `PublishImages` with its Update.
     */
    public fun publish(
        owner: FileOwner,
        fileId: String,
    ): FileItem {
        val file = present(owner, parse(fileId))
        publications.addressOf(file)?.let { return FileItem.of(file, it) }
        val prepared = publications.prepare(file)
        val address =
            try {
                unitOfWork.run { outbox ->
                    hold(owner, file.id)
                    publications.publish(prepared, outbox)
                }
            } catch (taken: UniqueViolationException) {
                // Two requests for the same file at once: the address that the first one made is the file's.
                publications.discard(prepared)
                publications.addressOf(file) ?: throw taken
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: Exception,
            ) {
                publications.discard(prepared)
                throw failure
            }
        return FileItem.of(file, address)
    }

    /** Takes the published copy back; nothing happens for a file that is not published. */
    public fun unpublish(
        owner: FileOwner,
        fileId: String,
        response: HttpServletResponse,
    ) {
        val file = present(owner, parse(fileId))
        unitOfWork.run { outbox -> publications.end(listOf(file), outbox) }
        response.status = HttpServletResponse.SC_NO_CONTENT
    }

    /** Removes a file of [owner]; `404` when the record has no such file. */
    public fun remove(
        owner: FileOwner,
        fileId: String,
        response: HttpServletResponse,
    ) {
        val id = parse(fileId)
        if (!unitOfWork.run { outbox -> files.remove(owner, id, outbox) }) throw NotFoundException()
        response.status = HttpServletResponse.SC_NO_CONTENT
    }

    // Removed while the copy was made: nothing to publish. Held, it is not removed before the publication commits.
    private fun hold(
        owner: FileOwner,
        fileId: UUID,
    ) {
        if (!files.lock(owner, fileId)) throw NotFoundException()
    }

    private fun present(
        owner: FileOwner,
        fileId: UUID,
    ) = files.find(owner, fileId) ?: throw NotFoundException()

    private fun parse(id: String): UUID = runCatching { UUID.fromString(id) }.getOrNull() ?: throw NotFoundException()

    @Suppress("ThrowsCount")
    private fun position(
        owner: FileOwner,
        after: List<String>,
        sort: FileSort,
    ): FilePosition {
        // The cursor belongs to the record it was made for.
        val invalid = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("cursor"))
        if (after.size != POSITION || after[0] != owner.id) throw invalid
        val id = runCatching { UUID.fromString(after[2]) }.getOrNull() ?: throw invalid
        return try {
            when (sort) {
                FileSort.NAME -> FilePosition(id, name = after[1])
                FileSort.SIZE -> FilePosition(id, size = after[1].toLong())
                FileSort.CREATED_AT -> FilePosition(id, createdAt = Instant.parse(after[1]))
            }
        } catch (_: RuntimeException) {
            throw invalid
        }
    }

    private fun idempotencyKey(request: HttpServletRequest): String? {
        val keys = request.getHeaders(HEADER)?.toList().orEmpty()
        if (keys.isEmpty() || idempotency == null) return null
        return keys.singleOrNull()?.takeIf(IdempotencyKeys::isValidKey)
            ?: throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(HEADER))
    }

    // A key belongs to the caller in the tenant.
    private fun subject(): String {
        val caller =
            TenantContext.currentCaller ?: throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(HEADER))
        return "${caller.id}@${TenantContext.currentTenantId ?: "host"}"
    }

    @Suppress("ThrowsCount")
    private fun replay(
        store: IdempotencyStore,
        subject: String,
        key: String,
        hash: String,
        found: IdempotencyRecord,
        response: HttpServletResponse,
    ) {
        var record = found
        val deadline = System.nanoTime() + WAIT_NANOS
        while (true) {
            if (record.requestHash != hash) throw PlatformException(PlatformErrors.IDEMPOTENCY_KEY_REUSE)
            record.response?.let { return write(response, it) }
            // The first request has claimed the key and not finished: give it a moment, then ask the client to come back.
            if (System.nanoTime() >= deadline) throw unavailable(null)
            Thread.sleep(POLL_MILLIS)
            record = store.find(subject, key) ?: throw unavailable(null)
        }
    }

    private fun write(
        response: HttpServletResponse,
        stored: IdempotencyResponse,
    ) {
        response.status = stored.status
        stored.contentType?.let { response.contentType = it }
        stored.location?.let { response.setHeader("Location", it) }
        response.outputStream.write(stored.body)
    }

    private fun unavailable(cause: Throwable?) = PlatformException(PlatformErrors.UNAVAILABLE, cause = cause)

    @Suppress("ThrowsCount")
    private fun readUpload(request: HttpServletRequest): FileUpload {
        val malformed = ValidationException.of(PlatformErrors.Items.MALFORMED, ProblemLocation.Pointer("/file"))
        if (request.contentType?.lowercase()?.startsWith("multipart/form-data") != true) throw malformed
        val part =
            try {
                request.getPart("file")
            } catch (_: ServletException) {
                throw malformed
            } catch (_: IOException) {
                throw malformed
            } catch (_: IllegalStateException) {
                throw malformed
            } ?: throw ValidationException.of(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/file"))
        return FileUpload(
            nameOf(part.getHeader("Content-Disposition"), part.submittedFileName),
            part.inputStream,
            displayName(request),
        )
    }

    // The display name of the person: the `name` claim of the bearer token, which the kernel's request filter has verified
    // before any handler runs. Absent when the token has none; the file then has no name of its adder, only its id.
    private fun displayName(request: HttpServletRequest): String? {
        val token = request.getHeader("Authorization")?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(BEARER.length)
        val payload = token?.split('.')?.getOrNull(1) ?: return null
        return runCatching {
            val text = String(Base64.getUrlDecoder().decode(payload), Charsets.UTF_8)
            json
                .readTree(text)
                .get("name")
                ?.takeIf { it.isString }
                ?.stringValue()
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    // filename* (RFC 6266) when it is there, otherwise filename; a plain name may carry the escapes browsers use for a
    // quote and line breaks.
    private fun nameOf(
        header: String?,
        fallback: String?,
    ): String? {
        val parsed = header?.let { runCatching { ContentDisposition.parse(it) }.getOrNull() }?.filename ?: return fallback
        val extended = header.contains("filename*", ignoreCase = true)
        return if (extended) {
            parsed
        } else {
            parsed
                .replace(
                    "%22",
                    "\"",
                ).replace("%0D", "\r")
                .replace("%0A", "\n")
                .replace("%0d", "\r")
                .replace("%0a", "\n")
        }
    }

    private companion object {
        const val HEADER = "Idempotency-Key"
        const val JSON = "application/json"
        const val CREATED = 201
        const val BEARER = "Bearer "
        const val POSITION = 3
        const val POLL_MILLIS = 50L
        const val WAIT_NANOS = 10_000_000_000L
    }
}
