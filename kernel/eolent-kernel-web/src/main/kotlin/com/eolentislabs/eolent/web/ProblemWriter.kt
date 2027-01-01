package com.eolentislabs.eolent.web

import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.PermissionNotHeldException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.LocalizationContext
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** What a problem details response says before it is localized. */
public class Problem(
    public val type: ErrorType,
    /** Named arguments of the code's messages; also written as extension properties. */
    public val arguments: Map<String, Any?> = emptyMap(),
    /** The items of `Eolent.Validation` or `Eolent.PermissionNotHeld`. */
    public val items: List<ValidationItem> = emptyList(),
    /** Set when [items] was capped (hub `spec/error-format.md` section 4). */
    public val itemsTruncated: Boolean = false,
    /** Headers that belong to the status, for example `Allow` of a `405`. */
    public val headers: Map<String, String> = emptyMap(),
) {
    public companion object {
        /** The problem an [EolentException] stands for. */
        public fun of(exception: EolentException): Problem =
            when (exception) {
                is ValidationException -> Problem(exception.type, exception.arguments, exception.items, exception.truncated)
                is PermissionNotHeldException -> Problem(exception.type, exception.arguments, exception.items)
                else -> Problem(exception.type, exception.arguments)
            }

        /** The platform problem of a status the framework answered (section 2). */
        public fun forStatus(status: Int): Problem = Problem(PlatformErrors.forStatus(status))

        /** `400 Eolent.Validation` with one item. */
        public fun validation(
            item: ValidationItem,
            headers: Map<String, String> = emptyMap(),
        ): Problem = Problem(PlatformErrors.VALIDATION, items = listOf(item), headers = headers)
    }
}

/**
 * Writes error responses in the shape of hub `spec/error-format.md`: `application/problem+json` with `type`, `title`,
 * `status`, `code`, `traceId` and, where they apply, `detail`, `errors` and the named arguments. Titles and details are
 * localized from `Accept-Language` with `Content-Language`, and error responses are never cached.
 */
public class ProblemWriter(
    private val localizer: MessageLocalizer,
    private val defaults: DefaultCultures,
) {
    private val logger: System.Logger = System.getLogger(ProblemWriter::class.java.name)
    private val mapper: JsonMapper = JsonMapper.builder().build()

    /** The names a value of [type] has in JSON. */
    internal fun propertiesOf(type: java.lang.reflect.Type): Set<String> {
        val config = mapper.serializationConfig()
        val javaType = mapper.constructType(type)
        val introspector = config.classIntrospectorInstance()
        return introspector
            .introspectForSerialization(javaType, introspector.introspectClassAnnotations(javaType))
            .findProperties()
            .map { it.name }
            .toSet()
    }

    /** Writes [problem] as the response. Does nothing when the response has already been committed. */
    public fun write(
        request: HttpServletRequest,
        response: HttpServletResponse,
        problem: Problem,
    ) {
        if (response.isCommitted) {
            logger.log(System.Logger.Level.WARNING, "The response was committed before the error ${problem.type.code} could be written")
            return
        }
        val localization = context(request)
        val title = localizer.localizeOrKey("${problem.type.code}.Title", localization)
        // A list, such as the properties of Eolent.Duplicate, reads as one in the sentence and stays a list in the body.
        val named = problem.arguments.mapValues { (_, value) -> if (value is List<*>) value.joinToString(", ") else value }
        val detail = localizer.localize("${problem.type.code}.Detail", localization, named)
        response.resetBuffer()
        // The headers that describe the body that failed are dropped; the ones of the whole response (CORS, security) stay.
        CONTENT_HEADERS.forEach { response.setHeader(it, null) }
        response.status = problem.type.status
        response.contentType = MEDIA_TYPE
        response.characterEncoding = "UTF-8"
        response.setHeader("Cache-Control", "no-store")
        if (title.culture != MessageLocalizer.UNTRANSLATED) response.setHeader("Content-Language", title.culture)
        if (problem.type.status == UNAUTHORIZED) response.setHeader("WWW-Authenticate", "Bearer")
        if (problem.type.status == UNAVAILABLE && response.getHeader("Retry-After") == null) response.setHeader("Retry-After", RETRY_AFTER)
        problem.headers.forEach { (name, value) -> response.setHeader(name, value) }
        val body = body(problem, title.text, detail?.text, localization, RequestTrace.of(request))
        mapper.writeValue(response.outputStream, body)
    }

    private fun body(
        problem: Problem,
        title: String,
        detail: String?,
        localization: LocalizationContext,
        trace: com.eolentislabs.eolent.kernel.events.TraceContext,
    ): ObjectNode {
        val body = mapper.createObjectNode()
        body.put("type", "urn:eolent:error:${problem.type.code}")
        body.put("title", title)
        body.put("status", problem.type.status)
        detail?.let { body.put("detail", it) }
        body.put("code", problem.type.code.value)
        body.put("traceId", trace.traceId)
        for ((name, value) in problem.arguments) {
            // The named arguments are extension properties (spec/localization.md section 4); none may shadow a standard member.
            if (name !in STANDARD) argument(problem, name, value)?.let { body.set(name, it) }
        }
        if (problem.items.isNotEmpty()) {
            val errors = body.putArray("errors")
            for (item in problem.items) {
                val node = errors.addObject().put("code", item.code.value)
                item.confirm?.let { node.put("confirm", it) }
                when (val location = item.location) {
                    is ProblemLocation.Pointer -> node.put("pointer", location.pointer)
                    is ProblemLocation.Parameter -> node.put("parameter", location.name)
                    ProblemLocation.Request -> Unit
                }
                itemDetail(problem, item, localization)?.let { node.put("detail", it) }
            }
            if (problem.itemsTruncated) body.put("errorsTruncated", true)
        }
        return body
    }

    // An argument that cannot be written as JSON is left out, so the error response is still written. Its string form is
    // not used instead: it could show internals the module did not mean to expose.
    private fun argument(
        problem: Problem,
        name: String,
        value: Any?,
    ): tools.jackson.databind.JsonNode? =
        try {
            mapper.valueToTree(value)
        } catch (exception: tools.jackson.core.JacksonException) {
            logger.log(
                System.Logger.Level.WARNING,
                "The argument $name of ${problem.type.code} cannot be written as JSON and is left out",
                exception,
            )
            null
        }

    // A PermissionNotHeld item's detail is the permission's name (spec/permissions.md section 2), which is never
    // translated; a validation item's detail is the localized message of its code with the item's arguments.
    private fun itemDetail(
        problem: Problem,
        item: ValidationItem,
        localization: LocalizationContext,
    ): String? =
        if (problem.type == PlatformErrors.PERMISSION_NOT_HELD) {
            item.detail
        } else {
            localizer.localize("${item.code}.Detail", localization, item.arguments)?.text
        }

    // The default cultures come from settings, which can fail; an error response must still be written, so a failed
    // lookup falls back to the culture of Accept-Language alone and is logged.
    @Suppress("TooGenericExceptionCaught")
    private fun context(request: HttpServletRequest): LocalizationContext {
        val acceptLanguage = request.getHeader("Accept-Language")
        return try {
            localizer.context(acceptLanguage, TenantContext.currentTenantId, defaults)
        } catch (exception: RuntimeException) {
            logger.log(System.Logger.Level.WARNING, "The default culture could not be read; the error response falls back to en", exception)
            LocalizationContext(localizer.chooseCulture(acceptLanguage))
        }
    }

    public companion object {
        public const val MEDIA_TYPE: String = "application/problem+json"
        private const val UNAUTHORIZED = 401
        private const val UNAVAILABLE = 503
        private const val RETRY_AFTER = "2"
        private val CONTENT_HEADERS = listOf("ETag", "Last-Modified", "Location", "Content-Disposition", "Content-Language")
        private val STANDARD = setOf("type", "title", "status", "detail", "instance", "code", "traceId", "errors", "errorsTruncated")
    }
}
