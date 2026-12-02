package com.eolentislabs.eolent.web.platform

import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.security.MessageDigest

/** The answer of the resources operation: the culture the request resolves to, and every message with the fallback applied. */
public data class LocalizationResources(
    val culture: String,
    val messages: Map<String, String>,
)

/**
 * `GET /api/v1/localization/resources/{culture}` (`localizationResourcesGet`, hub `spec/localization.md` section 6):
 * public, no tenant, the culture from the path only. It answers with `Content-Language`, an `ETag` and
 * `Cache-Control: public, max-age=300`, and `304` for a matching `If-None-Match`. The operation belongs to the platform
 * module `localization`, so it is registered only when that module is installed.
 */
@RestController
public class LocalizationResourcesController(
    private val localizer: MessageLocalizer,
    private val defaults: DefaultCultures,
) {
    @GetMapping("/api/v1/localization/resources/{culture}")
    @EolentOperation("localizationResourcesGet")
    public fun resources(
        @PathVariable culture: String,
        request: HttpServletRequest,
    ): ResponseEntity<LocalizationResources> {
        val (resolved, messages) = localizer.all(culture, defaults.deploymentDefault())
        val etag = "\"" + tag(resolved, messages) + "\""
        val matches = request.getHeader("If-None-Match")?.split(',')?.any { it.trim() == etag } == true
        val builder = if (matches) ResponseEntity.status(NOT_MODIFIED) else ResponseEntity.ok()
        return builder
            .header("Content-Language", resolved)
            .header("Cache-Control", "public, max-age=300")
            .eTag(etag)
            .body(if (matches) null else LocalizationResources(resolved, messages))
    }

    // The messages change only with a deployment, so their hash is a stable entity tag.
    private fun tag(
        culture: String,
        messages: Map<String, String>,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(culture.toByteArray())
        messages.toSortedMap().forEach { (key, text) ->
            digest.update(0)
            digest.update(key.toByteArray())
            digest.update(0)
            digest.update(text.toByteArray())
        }
        return digest.digest().toHexString().take(ETAG_LENGTH)
    }

    private companion object {
        const val NOT_MODIFIED = 304
        const val ETAG_LENGTH = 32
    }
}
