package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.concurrency.EntityTags
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.core.MethodParameter
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer

/**
 * Gives a handler marked with [EolentList] its [ListRequest]: the query string parsed against the declaration, and the
 * cursor decoded and checked against the request's order, filters, search and tenant.
 */
public class ListRequestResolver(
    private val cursors: ListCursors,
) : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter): Boolean = parameter.parameterType == ListRequest::class.java

    override fun resolveArgument(
        parameter: MethodParameter,
        mavContainer: ModelAndViewContainer?,
        webRequest: NativeWebRequest,
        binderFactory: WebDataBinderFactory?,
    ): ListRequest {
        val spec =
            checkNotNull(parameter.getMethodAnnotation(EolentList::class.java)) {
                "${parameter.method} takes a ListRequest but is not marked @EolentList."
            }
        val request = ListQueryParser.parse(webRequest.parameterMap.mapValues { it.value.toList() }, spec)
        // A repeated cursor is refused, not resolved to the first page; an empty one means the first page.
        val values = webRequest.getParameterValues("cursor").orEmpty()
        if (values.size > 1) throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("cursor"))
        val cursor = values.singleOrNull()?.takeIf { it.isNotEmpty() } ?: return request
        if (cursor.length >
            MAX_CURSOR_LENGTH
        ) {
            throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("cursor"))
        }
        return request.copy(after = cursors.decode(cursor, request, TenantContext.currentTenantId))
    }

    private companion object {
        const val MAX_CURSOR_LENGTH = 2000
    }
}

/** Builds the page of a list operation. */
public fun <T> ListCursors.page(
    items: List<T>,
    request: ListRequest,
    /** True when there are items after [items]. */
    hasMore: Boolean,
    /** The position of an item: what the next page starts after, for example its sort values and its id. */
    position: (T) -> List<String>,
    totalCount: Long? = null,
): ListPage<T> {
    require(totalCount == null || request.includeTotal) { "totalCount is answered only when the request sets includeTotal." }
    val next = if (hasMore && items.isNotEmpty()) encode(position(items.last()), request, TenantContext.currentTenantId) else null
    return ListPage(items, next, totalCount)
}

/** Optimistic concurrency on the web (hub `spec/api-conventions.md` section 7). */
public object Versions {
    /**
     * Checks the request's `If-Match` against the resource's [current] version.
     *
     * @throws com.eolentislabs.eolent.kernel.errors.PlatformException `428` without `If-Match`, `412` when it does not match.
     */
    public fun requireIfMatch(
        request: HttpServletRequest,
        current: String,
    ) {
        EntityTags.checkIfMatch(request.getHeader("If-Match"), current)
    }

    /** Sets the strong `ETag` of a resource whose version is [version]. */
    public fun setETag(
        response: HttpServletResponse,
        version: String,
    ) {
        response.setHeader("ETag", EntityTags.etag(version))
    }
}
