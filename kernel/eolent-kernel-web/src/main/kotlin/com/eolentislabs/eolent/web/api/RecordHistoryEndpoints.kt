package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.audit.AuditRedaction
import com.eolentislabs.eolent.kernel.audit.HistoryEntry
import com.eolentislabs.eolent.kernel.audit.HistoryPosition
import com.eolentislabs.eolent.kernel.audit.PersonNames
import com.eolentislabs.eolent.kernel.audit.RecordHistoryReader
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.openapi.ApiNotNull
import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.servlet.http.HttpServletResponse
import org.springframework.core.MethodParameter
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/**
 * The query of a history (hub `spec/history.md` section 3): `limit` and `cursor`. A handler takes it as it is;
 * [RecordHistoryEndpoints.page] reads it after it found the record, so a record that is not there is `404` whatever the
 * query says.
 */
public class HistoryQuery(
    public val parameters: Map<String, List<String>>,
)

internal class HistoryQueryResolver : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter): Boolean = parameter.parameterType == HistoryQuery::class.java

    override fun resolveArgument(
        parameter: MethodParameter,
        mavContainer: ModelAndViewContainer?,
        webRequest: NativeWebRequest,
        binderFactory: WebDataBinderFactory?,
    ): HistoryQuery = HistoryQuery(webRequest.parameterMap.mapValues { it.value.toList() })
}

/**
 * A property of an entity that holds the id of another record, whose name a history gives (hub `spec/history.md`
 * section 3.3). The name is given only to a caller who holds [readPermission], and the name of a deleted record only to
 * one who also holds [restorePermission].
 */
public class HistoryReference(
    /** The property as the API shows it: `widgetId`. */
    public val property: String,
    public val readPermission: String,
    /**
     * The names of the records with these ids that the caller can read, by the rules of their read: the tenant and record
     * access; the deleted ones as well when `includeDeleted`. An id that is not found is left out.
     */
    public val names: (ids: Set<UUID>, includeDeleted: Boolean) -> Map<UUID, String>,
    public val restorePermission: String? = null,
    /** The lines entity whose entries hold the property, when it is not the record itself. */
    public val entity: String? = null,
)

/** What the history of the records of one entity needs. */
public class RecordHistory(
    /** The module's manifest name: `sales`. */
    public val module: String,
    /** The entity of the record: `Order`. */
    public val entity: String,
    public val references: List<HistoryReference> = emptyList(),
    /** The properties that hold the id of a person, such as `ownerUserId`. */
    public val people: List<String> = emptyList(),
)

/** Who made a change, or for whom. */
public data class HistoryParty(
    val type: String,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val id: UUID? = null,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val level: String? = null,
    /** Missing when the caller may not see it, or the person is gone. */
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val name: String? = null,
)

/** The record or the line an entry is about. */
public data class HistoryResource(
    val type: String,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val id: String? = null,
)

/** One changed property. [old] and [new] are absent for a redacted value, and `null` when the property was or became empty. */
public data class HistoryChange(
    val path: String,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val old: Any? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val new: Any? = null,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val oldName: String? = null,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val newName: String? = null,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val redacted: Boolean? = null,
)

/** One entry of a history: what `spec/history.md` section 3.2 lists, and nothing else of the audit entry. */
public data class HistoryItem(
    val id: UUID,
    val occurredAt: Instant,
    val actor: HistoryParty,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val onBehalfOf: HistoryParty? = null,
    val kind: String,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val action: String? = null,
    val resource: HistoryResource,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val parent: HistoryResource? = null,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val changes: List<HistoryChange>? = null,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val changesTruncated: Boolean? = null,
    @ApiNotNull @get:JsonInclude(JsonInclude.Include.NON_NULL) val count: Int? = null,
)

/** A page of a history, newest first; [nextCursor] is `null` on the last page. */
public data class RecordHistoryPage(
    val items: List<HistoryItem>,
    val nextCursor: String?,
)

/**
 * The history of one record (hub `spec/history.md`), read from the audit log. A module answers
 * `GET /api/v1/<things>/{id}/history` with [page]; the operation is in its manifest with the permission
 * `Module.Plural.ReadHistory`, and the handler also requires the record's read:
 *
 * ```
 * @GetMapping("/api/v1/orders/{orderId}/history")
 * @EolentOperation("salesOrdersHistory", alsoRequires = ["Sales.Orders.Read"])
 * fun history(@PathVariable orderId: String, query: HistoryQuery, response: HttpServletResponse): RecordHistoryPage =
 *     histories.page(ORDER_HISTORY, query, response) { orders.get(orderId).id }
 * ```
 */
public class RecordHistoryEndpoints(
    private val reader: () -> RecordHistoryReader?,
    private val personNames: () -> PersonNames?,
    private val access: AccessEvaluator,
    private val cursors: ListCursors,
    private val modules: ModuleSet,
) {
    private val mapper = JsonMapper.builder().build()

    /**
     * A page of the history of the record that [record] finds by the rules of its own read: it returns the record's id, or
     * throws [com.eolentislabs.eolent.kernel.errors.NotFoundException].
     */
    public fun page(
        history: RecordHistory,
        query: HistoryQuery,
        response: HttpServletResponse,
        record: () -> UUID,
    ): RecordHistoryPage {
        response.setHeader("Cache-Control", "private, no-store")
        val id = record()
        val (limit, cursor) = read(query)
        val manifest = checkNotNull(modules.find(history.module)) { "The module \"${history.module}\" is not installed." }
        val type = "${manifest.pascalName}.${history.entity}"
        val tenant = TenantContext.requireTenantId()
        // A cursor belongs to one record of one entity.
        val request = ListRequest(limit = limit, sort = listOf(ListSort("history|$type|$id", descending = true)))
        val after = cursor?.let { position(cursors.decode(it, request, tenant)) }
        val source = checkNotNull(reader()) { "A history is read from the audit log: add the audit module." }
        val page = source.read(tenant, type, id.toString(), limit, after)
        val entries = page.items.map { mapper.readTree(it.json) }
        val names =
            Names(
                people = peopleNames(history, entries),
                linked = linkedNames(history, manifest.pascalName, entries),
                sensitive = manifest.entities.associate { "${manifest.pascalName}.${it.name}" to it.sensitiveProperties },
            )
        val items = page.items.zip(entries) { entry, json -> item(entry, json, history, type, names) }
        val last =
            page.items
                .lastOrNull()
                ?.takeIf { page.hasMore }
                ?.position
        val next = last?.let { cursors.encode(listOf(it.occurredAt.toString(), it.id.toString()), request, tenant) }
        return RecordHistoryPage(items, next)
    }

    private class Names(
        val people: Map<UUID, String>,
        /** By resource type and property. */
        val linked: Map<Pair<String, String>, Map<UUID, String>>,
        val sensitive: Map<String, List<String>>,
    )

    private fun read(query: HistoryQuery): Pair<Int, String?> {
        val problems = mutableListOf<ValidationItem>()
        var limit = DEFAULT_LIMIT
        var cursor: String? = null
        for ((name, values) in query.parameters) {
            val value = values.singleOrNull()
            val number = value?.takeIf { text -> text.all { it in '0'..'9' } }?.toIntOrNull()
            if (name == "limit" && number != null && number in 1..ListQueryParser.MAX_LIMIT) {
                limit = number
            } else if (name == "cursor" && !value.isNullOrEmpty() && value.length <= ListCursors.MAX_LENGTH) {
                cursor = value
            } else {
                problems += ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(name))
            }
        }
        if (problems.isNotEmpty()) throw ValidationException(problems)
        return limit to cursor
    }

    private fun position(values: List<String>): HistoryPosition =
        values
            .takeIf { it.size == 2 }
            ?.let { (at, id) -> runCatching { HistoryPosition(Instant.parse(at), UUID.fromString(id)) }.getOrNull() }
            ?: throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("cursor"))

    private fun holds(permission: String): Boolean {
        val caller = TenantContext.currentCaller ?: return false
        return access.holds(caller, TenantContext.currentTenantId, PermissionName(permission))
    }

    // The names are looked up now, and only for a caller who may see people; the name an entry of the log holds is not used.
    private fun peopleNames(
        history: RecordHistory,
        entries: List<JsonNode>,
    ): Map<UUID, String> {
        val source = personNames() ?: return emptyMap()
        if (PEOPLE_PERMISSIONS.none(::holds)) return emptyMap()
        val ids = mutableSetOf<UUID>()
        for (entry in entries) {
            listOf("actor", "onBehalfOf").forEach { party -> identifier(entry.get(party)?.get("id"))?.let(ids::add) }
            changes(entry)
                .filter { property(it) in history.people }
                .forEach { change -> listOf("old", "new").forEach { side -> identifier(change.get(side))?.let(ids::add) } }
        }
        // A display name that holds "@" is an address, whoever gave the names.
        return if (ids.isEmpty()) emptyMap() else source.names(ids).filterValues { '@' !in it }
    }

    private fun linkedNames(
        history: RecordHistory,
        module: String,
        entries: List<JsonNode>,
    ): Map<Pair<String, String>, Map<UUID, String>> =
        history.references
            .mapNotNull { reference ->
                val type = "$module.${reference.entity ?: history.entity}"
                val ids =
                    entries
                        .filter { typeOf(it) == type }
                        .flatMap(::changes)
                        .filter { property(it) == reference.property }
                        .flatMap { change -> listOfNotNull(identifier(change.get("old")), identifier(change.get("new"))) }
                        .toSet()
                if (ids.isEmpty() || !holds(reference.readPermission)) return@mapNotNull null
                val deleted = reference.restorePermission?.let(::holds) == true
                (type to reference.property) to reference.names(ids, deleted)
            }.toMap()

    private fun item(
        entry: HistoryEntry,
        json: JsonNode,
        history: RecordHistory,
        record: String,
        names: Names,
    ): HistoryItem {
        val type = typeOf(json) ?: record
        return HistoryItem(
            id = entry.position.id,
            occurredAt = entry.position.occurredAt,
            actor = checkNotNull(party(json.get("actor"), names)) { "The audit entry ${entry.position.id} has no actor." },
            onBehalfOf = party(json.get("onBehalfOf"), names),
            kind = checkNotNull(text(json, "kind")) { "The audit entry ${entry.position.id} has no kind." },
            action = text(json, "action"),
            resource = resource(json.get("resource")) ?: HistoryResource(record),
            parent = resource(json.get("parent")),
            changes =
                json.get("changes")?.let {
                    changes(json).map { change -> change(change, history, type, names) }
                },
            changesTruncated = json.get("changesTruncated")?.booleanValue(),
            count = json.get("count")?.intValue(),
        )
    }

    // A value the log recorded as redacted stays so, and so does one of a property that is sensitive under the manifest
    // loaded now.
    private fun change(
        change: JsonNode,
        history: RecordHistory,
        type: String,
        names: Names,
    ): HistoryChange {
        val path = text(change, "path").orEmpty()
        val property = property(change)
        val redacted = change.get("redacted")?.booleanValue() == true
        if (redacted || AuditRedaction.isSecret(property, names.sensitive[type].orEmpty())) {
            return HistoryChange(path, redacted = true)
        }
        val known = if (property in history.people) names.people else names.linked[type to property].orEmpty()
        return HistoryChange(
            path = path,
            old = change.get("old"),
            new = change.get("new"),
            oldName = identifier(change.get("old"))?.let(known::get),
            newName = identifier(change.get("new"))?.let(known::get),
        )
    }

    private fun party(
        node: JsonNode?,
        names: Names,
    ): HistoryParty? =
        node?.takeIf { it.isObject }?.let { party ->
            val id = identifier(party.get("id"))
            HistoryParty(text(party, "type").orEmpty(), id, text(party, "level"), id?.let(names.people::get))
        }

    private fun resource(node: JsonNode?): HistoryResource? =
        node?.takeIf { it.isObject }?.let { HistoryResource(text(it, "type").orEmpty(), text(it, "id")) }

    private fun typeOf(entry: JsonNode): String? = text(entry.get("resource"), "type")

    private fun changes(entry: JsonNode): List<JsonNode> =
        entry
            .get("changes")
            ?.takeIf { it.isArray }
            ?.values()
            ?.toList()
            .orEmpty()

    // The property a change is of: the first segment of its JSON pointer.
    private fun property(change: JsonNode): String =
        text(change, "path")
            .orEmpty()
            .split('/')
            .getOrNull(1)
            .orEmpty()

    private fun text(
        node: JsonNode?,
        name: String,
    ): String? = node?.get(name)?.takeIf { it.isString }?.stringValue()

    private fun identifier(node: JsonNode?): UUID? =
        node?.takeIf { it.isString }?.let { runCatching { UUID.fromString(it.stringValue()) }.getOrNull() }

    public companion object {
        /** The entries of a page when the request says nothing. */
        public const val DEFAULT_LIMIT: Int = 20

        private val PEOPLE_PERMISSIONS = listOf("Identity.People.Read", "Identity.Users.Read")
    }
}
