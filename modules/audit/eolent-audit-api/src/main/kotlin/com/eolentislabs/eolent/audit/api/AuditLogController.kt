package com.eolentislabs.eolent.audit.api

import com.eolentislabs.eolent.audit.application.AuditFilter
import com.eolentislabs.eolent.audit.application.AuditLogReader
import com.eolentislabs.eolent.audit.application.AuditPosition
import com.eolentislabs.eolent.audit.application.AuditRange
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.openapi.ApiNotNull
import com.eolentislabs.eolent.web.security.EolentOperation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/**
 * An audit entry as the API shows it: the entry exactly as it was recorded (hub `spec/audit.md` section 2, schema
 * `audit-entry.schema.json`). It only describes the body; the handlers send the stored entry itself, so properties the
 * schema allows beyond these (`x-` properties, `client`) are kept.
 */
public data class AuditEntryView(
    val id: UUID,
    val occurredAt: Instant,
    val tenantId: UUID?,
    val actor: Map<String, Any?>,
    @ApiNotNull val onBehalfOf: Map<String, Any?>? = null,
    val kind: String,
    val outcome: String,
    @ApiNotNull val operation: String? = null,
    @ApiNotNull val action: String? = null,
    @ApiNotNull val resource: Map<String, Any?>? = null,
    @ApiNotNull val changes: List<Map<String, Any?>>? = null,
    @ApiNotNull val changesTruncated: Boolean? = null,
    @ApiNotNull val suppressed: Int? = null,
    @ApiNotNull val count: Int? = null,
    val traceId: String,
)

/** A page of the audit log, as the API describes it. */
public data class AuditEntryPage(
    val items: List<AuditEntryView>,
    val nextCursor: String? = null,
    @ApiNotNull val totalCount: Long? = null,
)

/**
 * The audit log of the current tenant (hub `spec/audit.md` section 6): read only, newest first, filtered by the entry's
 * fields. An entry of another tenant, a missing one and an id that is not a UUID are the same `404`. Never cached.
 */
@RestController
public class AuditLogController(
    private val reader: AuditLogReader,
    private val cursors: ListCursors,
    private val modules: ModuleSet,
) {
    private val mapper = JsonMapper.builder().build()

    @GetMapping("/api/v1/audit-logs")
    @EolentOperation("auditAuditLogsList")
    @EolentList(
        filters = [
            ListFilter("occurredAt", ListFilterType.DATE_TIME, range = true),
            ListFilter("actor.id", ListFilterType.UUID),
            ListFilter("actor.type"),
            ListFilter("onBehalfOf.id", ListFilterType.UUID),
            ListFilter("kind"),
            ListFilter("outcome"),
            ListFilter("operation"),
            ListFilter("resource.type"),
            ListFilter("resource.id"),
            ListFilter("traceId"),
        ],
        sortable = ["occurredAt"],
        defaultSort = "-occurredAt",
    )
    @ApiResponse(responseCode = "200", content = [Content(mediaType = JSON, schema = Schema(implementation = AuditEntryPage::class))])
    public fun list(
        request: ListRequest,
        response: HttpServletResponse,
    ): ListPage<JsonNode> {
        // Never cached, whatever the answer: the problem of a refused list is no-store as well.
        noStore(response)
        val tenant = TenantContext.requireTenantId()
        val sort = request.sort.singleOrNull() ?: throw invalid("sort")
        // A time is filtered by a range only: an exact instant would silently match nothing.
        if ("occurredAt" in request.equal) throw invalid("filter[occurredAt]")
        val filter =
            AuditFilter(
                equal = request.equal.mapValues { (_, values) -> values.map(Any::toString) },
                occurredAt = request.ranges.map { AuditRange(it.operator, it.value as Instant) },
                hiddenResourceTypes = hiddenResourceTypes(),
            )
        val after = request.after.takeIf { it.isNotEmpty() }?.let(::position)
        val total = if (request.includeTotal) reader.count(tenant, filter) else null
        val page = reader.page(tenant, filter, request.limit, after, ascending = !sort.descending)
        val items = page.items.map(mapper::readTree)
        val positions = page.items.indices.associateBy({ items[it] }, { page.positions[it] })
        return cursors.page(
            items,
            request,
            page.hasMore,
            { item: JsonNode -> positions.getValue(item).let { listOf(it.occurredAt.toString(), it.id.toString()) } },
            total,
        )
    }

    @GetMapping("/api/v1/audit-logs/{id}")
    @EolentOperation("auditAuditLogsGet")
    @ApiResponse(responseCode = "200", content = [Content(mediaType = JSON, schema = Schema(implementation = AuditEntryView::class))])
    public fun get(
        @PathVariable id: String,
        response: HttpServletResponse,
    ): JsonNode {
        // Never cached, whatever the answer: a 404 is no-store as well.
        noStore(response)
        val entryId =
            runCatching { UUID.fromString(id) }.getOrNull()?.takeIf { it.toString() == id.lowercase() } ?: throw NotFoundException()
        val entry = reader.get(TenantContext.requireTenantId(), entryId, hiddenResourceTypes()) ?: throw NotFoundException()
        return mapper.readTree(entry)
    }

    // An entry about a record of an entity with record access is shown only to a reader who also holds that entity's
    // readAll (hub ADR 0034, spec/audit.md section 6): the types of the others are left out. With no record scope bound
    // the reader holds nothing, so nothing of those entities is shown. Lines take the record access of their record
    // (spec/lines.md), so their entries go with it.
    private fun hiddenResourceTypes(): Set<String> {
        val scope = RecordScopes.current
        return modules.manifests
            .flatMap { manifest ->
                manifest.entities.mapNotNull { entity ->
                    val record =
                        entity.linesOf?.let { of -> manifest.entities.find { "${manifest.pascalName}.${it.name}" == of } } ?: entity
                    record.recordAccess
                        ?.takeIf { scope?.holds(it.readAll) != true }
                        ?.let { "${manifest.pascalName}.${entity.name}" }
                }
            }.toSet()
    }

    private fun noStore(response: HttpServletResponse) {
        response.setHeader("Cache-Control", "private, no-store")
    }

    // The cursor's position: the time and the id of the last entry of the previous page.
    private fun position(values: List<String>): AuditPosition =
        values
            .takeIf { it.size == 2 }
            ?.let { (occurredAt, id) -> runCatching { AuditPosition(Instant.parse(occurredAt), UUID.fromString(id)) }.getOrNull() }
            ?: throw invalid("cursor")

    private fun invalid(parameter: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(parameter))

    private companion object {
        const val JSON = "application/json"
    }
}
