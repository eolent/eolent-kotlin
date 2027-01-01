package com.eolentislabs.eolent.files.api

import com.eolentislabs.eolent.files.application.FileRows
import com.eolentislabs.eolent.files.application.FileStore
import com.eolentislabs.eolent.files.application.PublicImage
import com.eolentislabs.eolent.files.application.PublicImagePublications
import com.eolentislabs.eolent.files.application.PublicImages
import com.eolentislabs.eolent.files.application.RecordWithFiles
import com.eolentislabs.eolent.files.contracts.FileOwner
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.persistence.EntityManager
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.filter.OncePerRequestFilter
import java.net.URI
import java.time.Clock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Whether a publication still answers: its record and file are there, its tenant active and its entity still declares it. */
public fun interface PublishedRecords {
    public fun answers(image: PublicImage): Boolean
}

/** [PublishedRecords] over the manifests, the tenants and the records' own entities. */
public class RecordsOfPublishedImages(
    private val modules: ModuleSet,
    private val records: List<RecordWithFiles>,
    private val tenants: () -> TenantDirectory?,
    private val tenancy: () -> TenancyOptions?,
    private val entities: () -> EntityManager,
    private val unitOfWork: UnitOfWork,
    private val files: FileRows,
) : PublishedRecords {
    override fun answers(image: PublicImage): Boolean {
        val record = records.firstOrNull { it.ownerType == image.ownerType } ?: return false
        if (!declares(image.ownerType)) return false
        val tenant = tenancy()?.builtInTenant?.takeIf { it.id == image.tenantId } ?: tenants()?.findById(image.tenantId)
        if (tenant?.status != TenantStatus.ACTIVE) return false
        val id = runCatching { UUID.fromString(image.ownerId) }.getOrNull() ?: return false
        // No caller: the record is read as the system reads it, under the tenant and the soft delete filters.
        return RecordScopes.runAsSystem {
            TenantContext.inTenant(image.tenantId) {
                unitOfWork.run {
                    // The file too: one removed while it was being published leaves its publication behind.
                    files.find(image.tenantId, FileOwner(image.ownerType, image.ownerId), image.fileId) != null &&
                        entities().find(record.entityType, id) != null
                }
            }
        }
    }

    private fun declares(ownerType: String): Boolean =
        modules.manifests.any { m -> m.entities.any { it.publicImages && "${m.pascalName}.${it.name}" == ownerType } }
}

/** How many requests a client address may make in a minute, counted by each instance for itself. */
public class PublicImageRate(
    private val perMinute: Int,
    private val clock: Clock,
) {
    private val counts = ConcurrentHashMap<String, Pair<Long, Int>>()

    public fun accept(client: String): Boolean {
        val minute = clock.millis() / MINUTE
        if (counts.size > MOST_CLIENTS) counts.values.removeIf { it.first != minute }
        val count = counts.merge(client, minute to 1) { old, _ -> if (old.first == minute) minute to old.second + 1 else minute to 1 }
        return count!!.second <= perMinute
    }

    private companion object {
        const val MINUTE = 60_000L
        const val MOST_CLIENTS = 10_000
    }
}

/** `GET /api/v1/public-images/{token}`: the published copy, for anybody (hub spec/files.md section 8.5). */
@RestController
public class PublicImagesController(
    private val publications: PublicImagePublications,
    private val records: PublishedRecords,
    private val store: FileStore,
    private val settings: Settings,
    private val rate: PublicImageRate,
) {
    @GetMapping("/api/v1/public-images/{token}")
    @EolentOperation("filesPublicImageGet")
    public fun get(
        @PathVariable token: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        limit(request, response)
        // The same answer, never cached, for no such publication and for one that no longer answers.
        val image = publications.find(token)?.takeIf(records::answers)
        val content = image?.let { store.openRead(it.storageKey) }
        if (image == null || content == null) {
            response.setHeader("Cache-Control", "no-store")
            throw NotFoundException()
        }
        content.use {
            response.status = HttpServletResponse.SC_OK
            response.contentType = image.contentType
            response.setContentLengthLong(image.size)
            response.setHeader("Content-Disposition", "inline")
            response.setHeader("X-Content-Type-Options", "nosniff")
            response.setHeader("Content-Security-Policy", "default-src 'none'; sandbox")
            response.setHeader("Cross-Origin-Resource-Policy", "cross-origin")
            response.setHeader("Cache-Control", "public, max-age=${settings.long(PublicImages.CACHE_SECONDS).coerceAtLeast(0)}")
            response.setHeader("ETag", "\"${image.token}\"")
            it.copyTo(response.outputStream)
        }
    }

    private fun limit(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        if (!rate.accept(request.remoteAddr ?: "")) {
            response.setHeader("Retry-After", "60")
            throw PlatformException(PlatformErrors.RATE_LIMITED)
        }
    }
}

/** A host name of its own for pictures (`eolent.files.public.base-url`) answers the published pictures and nothing else. */
public class PublicImageHostFilter(
    private val baseUrl: URI,
) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val picture =
            (request.method == "GET" || request.method == "HEAD") && request.requestURI.startsWith(request.contextPath + PublicImages.PATH)
        if (!picture && request.serverName.equals(baseUrl.host, ignoreCase = true)) {
            response.status = HttpServletResponse.SC_NOT_FOUND
        } else {
            chain.doFilter(request, response)
        }
    }
}
