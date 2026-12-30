package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.security.EolentRequestFilter
import jakarta.servlet.http.HttpServletRequest
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * Answers the import operation of an entity (hub `spec/import.md`): reads the body, checks it as a whole, runs the rows of
 * the [ImportAction] in one batch of the unit of work, which keeps all of them or nothing, records the import and writes
 * the details of the errors. The permissions are checked before, by the request filter.
 */
public class ImportEndpoints(
    private val unitOfWork: () -> UnitOfWork,
    private val audit: () -> AuditTrail?,
    private val localizer: MessageLocalizer,
    private val cultures: DefaultCultures,
    private val mapper: JsonMapper,
    /** The most rows of one request (`eolent.import.max-rows`). */
    private val maxRows: Int = DEFAULT_MAX_ROWS,
) {
    init {
        require(maxRows > 0) { "eolent.import.max-rows is at least 1, not $maxRows." }
    }

    public fun <T : Any> run(
        action: ImportAction<T>,
        request: HttpServletRequest,
    ): ImportResponse {
        checkOperation(action, request)
        requireJson(request)
        val bytes = bytes(request)
        val (dryRun, rows) = read(tree(bytes))
        val names = names(bytes)
        val unit = unitOfWork()
        val response =
            unit.runBatch({ answer: ImportResponse -> !answer.dryRun && answer.errors.isEmpty() }) { batch ->
                val outcome = ImportRun(action, batch).execute(rows, names)
                val created = if (outcome.errors.isEmpty()) outcome.right else 0
                // Outside the items: the entry and the claim of an Idempotency-Key belong to the request.
                if (!dryRun && outcome.errors.isEmpty()) {
                    unit.run { outbox -> audit()?.recordImport(outbox, action.module, action.entity, created) }
                }
                ImportResponse(
                    dryRun,
                    outcome.right.takeIf { dryRun },
                    created.takeUnless { dryRun },
                    outcome.skipped,
                    localized(outcome.errors.take(MAX_ERRORS), request),
                    true.takeIf { outcome.errors.size > MAX_ERRORS },
                )
            }
        // Nothing was kept, but the claim of an Idempotency-Key still has to be saved so that this answer can be stored.
        if (!dryRun && response.errors.isNotEmpty()) unit.run { }
        return response
    }

    // What the handler's mark and the action must agree on; a mistake here would leave a permission unchecked.
    private fun checkOperation(
        action: ImportAction<*>,
        request: HttpServletRequest,
    ) {
        val operation = EolentRequestFilter.operationOf(request)
        check(
            operation?.permission?.toString() == action.importPermission &&
                operation.alsoRequires.any { it.toString() == action.createPermission } &&
                operation.dryRunUnkeyed,
        ) {
            "The import of ${action.entity} must be answered by the operation ${action.operationPrefix}Import, permission " +
                "${action.importPermission}, marked alsoRequires = [\"${action.createPermission}\"] and dryRunUnkeyed = true."
        }
    }

    private fun requireJson(request: HttpServletRequest) {
        val type =
            request.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
        if (type == null || !(type == "application/json" || type.endsWith("+json"))) {
            throw PlatformException(PlatformErrors.forStatus(UNSUPPORTED_MEDIA_TYPE), "The body of an import is JSON.")
        }
    }

    private fun bytes(request: HttpServletRequest): ByteArray {
        val bytes = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
        if (bytes.size > MAX_BODY_BYTES) throw PlatformException(PlatformErrors.PAYLOAD_TOO_LARGE, "The body is too large.")
        return bytes
    }

    private fun tree(bytes: ByteArray): JsonNode {
        val body =
            try {
                mapper.readTree(bytes)
            } catch (
                @Suppress("SwallowedException") malformed: JacksonException,
            ) {
                null
            }
        return body as? ObjectNode ?: throw ValidationException.of(PlatformErrors.Items.MALFORMED, ProblemLocation.Request)
    }

    // The names of the properties of each row as the body writes them, for a body that read() has accepted: the tree
    // keeps only the last value of a name written twice, so it cannot say that there was a first one.
    private fun names(bytes: ByteArray): List<List<String>> =
        mapper.createParser(bytes).use { parser ->
            // Keyed and picked as the tree does it.
            val arrays = LinkedHashMap<String, List<List<String>>>()
            parser.nextToken()
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                val name = parser.currentName()
                val rows = mutableListOf<List<String>>()
                if (parser.nextToken() == JsonToken.START_ARRAY) {
                    while (parser.nextToken() != JsonToken.END_ARRAY) rows += objectNames(parser)
                } else {
                    parser.skipChildren()
                }
                arrays[name] = rows
            }
            arrays.entries
                .lastOrNull { it.key.equals("rows", ignoreCase = true) }
                ?.value
                .orEmpty()
        }

    private fun objectNames(parser: JsonParser): List<String> {
        val names = mutableListOf<String>()
        if (parser.currentToken() == JsonToken.START_OBJECT) {
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                names += parser.currentName()
                parser.nextToken()
                parser.skipChildren()
            }
        } else {
            parser.skipChildren()
        }
        return names
    }

    // What is wrong with the request as a whole (spec/import.md section 2); what is wrong inside a row is in the answer.
    private fun read(body: JsonNode): Pair<Boolean, List<Map<String, Any?>>> {
        val problems = mutableListOf<ValidationItem>()
        val dryRun = property(body, "dryRun")
        when {
            dryRun == null || dryRun.isNull -> problems += item(PlatformErrors.Items.REQUIRED, "/dryRun")
            !dryRun.isBoolean -> problems += item(PlatformErrors.Items.INVALID, "/dryRun")
        }
        val rows = rows(property(body, "rows"), problems)
        if (problems.isNotEmpty()) throw ValidationException(problems)
        return checkNotNull(dryRun).booleanValue() to rows
    }

    private fun rows(
        source: JsonNode?,
        problems: MutableList<ValidationItem>,
    ): List<Map<String, Any?>> {
        when {
            source == null || source.isNull -> {
                problems += item(PlatformErrors.Items.REQUIRED, "/rows")
            }

            !source.isArray -> {
                problems += item(PlatformErrors.Items.INVALID, "/rows")
            }

            source.isEmpty -> {
                problems += item(PlatformErrors.Items.REQUIRED, "/rows")
            }

            source.size() > maxRows -> {
                problems += item(PlatformErrors.Items.OUT_OF_RANGE, "/rows")
            }

            else -> {
                return source.values().mapIndexedNotNull { index, row ->
                    if (row is ObjectNode) {
                        @Suppress("UNCHECKED_CAST")
                        mapper.treeToValue(row, Map::class.java) as Map<String, Any?>
                    } else {
                        problems += item(PlatformErrors.Items.INVALID, "/rows/$index")
                        null
                    }
                }
            }
        }
        return emptyList()
    }

    private fun item(
        code: ErrorCode,
        pointer: String,
    ) = ValidationItem(code, ProblemLocation.Pointer(pointer))

    private fun localized(
        errors: List<Pair<Int, RowError>>,
        request: HttpServletRequest,
    ): List<ImportRowError> {
        if (errors.isEmpty()) return emptyList()
        val context = localizer.context(request.getHeader("Accept-Language"), TenantContext.currentTenantId, cultures)
        return errors.map { (row, error) ->
            val detail = localizer.localize("${error.code}.Detail", context, error.arguments)?.text
            ImportRowError(row, error.field, error.code.value, detail)
        }
    }

    public companion object {
        /** The most rows of a request when the operator sets no limit. */
        public const val DEFAULT_MAX_ROWS: Int = 5000

        /** The most items of `errors` in an answer. */
        public const val MAX_ERRORS: Int = 1000

        /** The largest body of an import: the limit of rows with room for long ones. */
        public const val MAX_BODY_BYTES: Int = 30_000_000

        private const val UNSUPPORTED_MEDIA_TYPE = 415

        // The property under its name in any case; the last one wins.
        internal fun property(
            body: JsonNode,
            name: String,
        ): JsonNode? = body.propertyNames().lastOrNull { it.equals(name, ignoreCase = true) }?.let(body::get)
    }
}
