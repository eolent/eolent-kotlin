package com.eolentislabs.eolent.localization.api

import com.eolentislabs.eolent.localization.application.LocalizationResourcesService
import com.eolentislabs.eolent.localization.contracts.LocalizationResources
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

/**
 * `GET /api/v1/localization/resources/{culture}` (`localizationResourcesGet`, hub `spec/localization.md` section 6):
 * public, no tenant, the culture from the path only. It answers with `Content-Language`, an `ETag` and
 * `Cache-Control: public, max-age=300`, and `304` for a matching `If-None-Match`.
 */
@RestController
public class LocalizationResourcesController(
    private val service: LocalizationResourcesService,
) {
    @GetMapping("/api/v1/localization/resources/{culture}")
    @EolentOperation("localizationResourcesGet")
    public fun resources(
        @PathVariable culture: String,
        request: HttpServletRequest,
    ): ResponseEntity<LocalizationResources> {
        val result = service.get(culture)
        val etag = "\"" + result.contentHash + "\""
        val matches = matches(request.getHeaders("If-None-Match")?.toList().orEmpty(), etag)
        val builder = if (matches) ResponseEntity.status(NOT_MODIFIED) else ResponseEntity.ok()
        return builder
            .header("Content-Language", result.resources.culture)
            .header("Cache-Control", CACHE_CONTROL)
            .eTag(etag)
            .body(if (matches) null else result.resources)
    }

    // If-None-Match is a list of entity tags, or *. A weak tag matches too: for a GET the comparison is weak (RFC 9110
    // section 13.1.2).
    private fun matches(
        headers: List<String>,
        etag: String,
    ): Boolean =
        headers.any { header ->
            header.trim() == "*" || header.split(',').map(String::trim).any { it == etag || it == "W/$etag" }
        }

    public companion object {
        /** The `Cache-Control` of the resources (section 6). */
        public const val CACHE_CONTROL: String = "public, max-age=300"
        private const val NOT_MODIFIED = 304
    }
}
