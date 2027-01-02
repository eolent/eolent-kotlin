package com.eolentislabs.eolent.files.application

import com.eolentislabs.eolent.kernel.audit.AuditChange
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.settings.Settings
import tools.jackson.databind.node.JsonNodeFactory
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import java.util.UUID

/** The names and limits of public pictures (hub spec/files.md section 8). */
public object PublicImages {
    /** The setting of the longest side of a copy. */
    public const val MAX_SIDE: String = "Files.Public.MaxSide"

    /** The setting of how long a copy may be cached. */
    public const val CACHE_SECONDS: String = "Files.Public.CacheSeconds"

    /** A picture with more pixels is refused before it is decoded. */
    public const val MAX_PIXELS: Long = 50_000_000

    /** The path in front of the token of a public address. */
    public const val PATH: String = "/api/v1/public-images/"
}

/** Why there is no copy of a picture. */
public enum class PublicImageRefusal {
    /** The content is not a whole JPEG or PNG picture. */
    NOT_AN_IMAGE,

    /** The picture has more than [PublicImages.MAX_PIXELS] pixels; it is not decoded. */
    TOO_LARGE,
}

/** A published copy, or the reason there is none. */
public sealed interface PublicImageCopy {
    public class Encoded(
        public val content: ByteArray,
        /** `image/jpeg` or `image/png`. */
        public val contentType: String,
    ) : PublicImageCopy

    public data class Refused(
        val reason: PublicImageRefusal,
    ) : PublicImageCopy
}

/**
 * Makes the published copy of a picture (spec/files.md section 8.3): a new JPEG or PNG of the same type, turned as the
 * camera meant, in sRGB, its longer side at most `maxSide` pixels, with no metadata of the original.
 */
public fun interface PublicImageEncoder {
    public fun encode(
        content: InputStream,
        maxSide: Int,
    ): PublicImageCopy
}

/** A publication: what the address with [token] serves. */
public data class PublicImage(
    val token: String,
    val tenantId: UUID,
    val fileId: UUID,
    val ownerType: String,
    val ownerId: String,
    val storageKey: String,
    val contentType: String,
    val size: Long,
)

/** The rows of the publications. Writes join the caller's transaction. */
public interface PublicImageRows {
    /** The publication of [token], of whatever tenant. */
    public fun findByToken(token: String): PublicImage?

    public fun findByFiles(
        tenantId: UUID,
        fileIds: Collection<UUID>,
    ): List<PublicImage>

    /** [findByFiles] as last committed, for ending them: a locking read. */
    public fun findToEnd(
        tenantId: UUID,
        fileIds: Collection<UUID>,
    ): List<PublicImage>

    /** Inserts the publication and the row of its content. */
    public fun publish(image: PublicImage)

    /** Deletes the publication and records [at] as the time its content was removed. */
    public fun end(
        image: PublicImage,
        at: java.time.Instant,
    )
}

/**
 * Publishing and taking back the public copy of a file. It checks **no permission**: the caller has checked the record
 * and the permission.
 */
@Suppress("LongParameterList")
public class PublicImagePublications(
    private val rows: PublicImageRows,
    private val store: FileStore,
    private val encoder: PublicImageEncoder,
    private val settings: Settings,
    private val audit: AuditTrail?,
    private val clock: Clock,
    private val baseUrl: URI? = null,
    private val logger: System.Logger = System.getLogger(PublicImagePublications::class.java.name),
) {
    private val random = SecureRandom()

    /** The public address of each published file of [files], by file id. */
    public fun addresses(files: Collection<StoredFile>): Map<UUID, String> =
        if (files.isEmpty()) {
            emptyMap()
        } else {
            rows.findByFiles(files.first().tenantId, files.map { it.id }).associate { it.fileId to address(it.token) }
        }

    public fun address(token: String): String = (baseUrl?.toString()?.trimEnd('/') ?: "") + PublicImages.PATH + token

    public fun find(token: String): PublicImage? = rows.findByToken(token)

    /**
     * Makes the copy of [file] and stores its content; [publish] then adds the publication to a unit of work. When that
     * unit of work does not commit, [discard] the prepared copy.
     */
    @Suppress("ThrowsCount")
    public fun prepare(file: StoredFile): PublicImage {
        if (file.contentType != "image/jpeg" && file.contentType != "image/png") throw refused(NOT_AN_IMAGE)
        val maxSide = settings.long(PublicImages.MAX_SIDE).coerceIn(1, MAX_SIDE_LIMIT).toInt()
        val copy =
            try {
                (store.openRead(file.storageKey) ?: throw unavailable(null)).use { encoder.encode(it, maxSide) }
            } catch (exception: FileStoreException) {
                throw unavailable(exception)
            }
        val encoded =
            when (copy) {
                is PublicImageCopy.Refused -> {
                    throw refused(if (copy.reason == PublicImageRefusal.TOO_LARGE) TOO_LARGE else NOT_AN_IMAGE)
                }

                is PublicImageCopy.Encoded -> {
                    copy
                }
            }
        val key = StorageKeys.new(file.tenantId)
        try {
            store.write(key, ByteArrayInputStream(encoded.content))
        } catch (exception: FileStoreException) {
            throw unavailable(exception)
        }
        val token = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        return PublicImage(
            Base64.getUrlEncoder().withoutPadding().encodeToString(token),
            file.tenantId,
            file.id,
            file.ownerType,
            file.ownerId,
            key,
            encoded.contentType,
            encoded.content.size.toLong(),
        )
    }

    /**
     * Adds the publication to the unit of work that runs [outbox] and returns its address; a file that is published
     * already keeps its address, and the prepared copy is discarded.
     */
    public fun publish(
        prepared: PublicImage,
        outbox: Outbox,
    ): String {
        val existing = rows.findByFiles(prepared.tenantId, listOf(prepared.fileId)).firstOrNull()
        if (existing != null) {
            discard(prepared)
            return address(existing.token)
        }
        rows.publish(prepared)
        record(outbox, prepared, published = true)
        return address(prepared.token)
    }

    /** The address of a published file, or null. */
    public fun addressOf(file: StoredFile): String? = addresses(listOf(file))[file.id]

    /** Ends the publications of [files] in the caller's unit of work. */
    public fun end(
        files: Collection<StoredFile>,
        outbox: Outbox,
    ) {
        if (files.isEmpty()) return
        for (image in rows.findToEnd(files.first().tenantId, files.map { it.id })) {
            rows.end(image, clock.instant())
            record(outbox, image, published = false)
        }
    }

    public fun discard(prepared: PublicImage) {
        try {
            store.delete(prepared.storageKey)
        } catch (exception: FileStoreException) {
            logger.log(System.Logger.Level.WARNING, "A public copy that was not published stays until the cleanup", exception)
        }
    }

    // Never the token or the address in the audit log: who reads it must not get the picture by that.
    private fun record(
        outbox: Outbox,
        image: PublicImage,
        published: Boolean,
    ) {
        val nodes = JsonNodeFactory.instance
        audit?.recordChange(
            outbox,
            "files",
            "StoredFile",
            AuditKind.UPDATE,
            image.fileId.toString(),
            listOf(AuditChange.changed("/public", nodes.booleanNode(!published), nodes.booleanNode(published))),
        )
        val data = mapOf("fileId" to image.fileId, "ownerType" to image.ownerType, "ownerId" to image.ownerId)
        outbox.publish(
            if (published) "files.image.published" else "files.image.unpublished",
            if (published) data + ("publicUrl" to address(image.token)) else data,
            image.fileId.toString(),
        )
    }

    private fun refused(code: ErrorCode): ValidationException = ValidationException(listOf(ValidationItem(code)))

    private fun unavailable(cause: Throwable?): PlatformException = PlatformException(PlatformErrors.UNAVAILABLE, cause = cause)

    private companion object {
        const val TOKEN_BYTES = 16
        const val MAX_SIDE_LIMIT = 20_000L
        val NOT_AN_IMAGE = ErrorCode("Files.Public.NotAnImage")
        val TOO_LARGE = ErrorCode("Files.Public.ImageTooLarge")
    }
}
