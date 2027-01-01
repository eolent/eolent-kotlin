package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.security.EolentRequestFilter
import jakarta.servlet.http.HttpServletRequest

/** The error of one record before its row and its detail are written. */
private class Refusal(
    val field: String?,
    val code: ErrorCode,
    val arguments: Map<String, Any?> = emptyMap(),
)

/**
 * Answers the operations over several records of an entity (hub ADR 0051, `spec/many-rows.md`): `delete-many`,
 * `change-many` and `restore-many`. It reads and checks the request as a whole, runs the module's ordinary use case for
 * each record in one batch of the unit of work, which keeps all of them or nothing, records the one entry of the request
 * and writes the errors. The permissions are checked before, by the request filter.
 */
public class BulkEndpoints(
    private val unitOfWork: () -> UnitOfWork,
    private val audit: () -> AuditTrail?,
    private val modules: ModuleSet,
    private val localizer: MessageLocalizer,
    private val cultures: DefaultCultures,
    private val bodies: BulkBodies,
) {
    /**
     * `delete-many`: [one] deletes the record of an item, checking [BulkItem.requireVersion] first, and answers the version
     * it has now, or null when it was removed for good.
     */
    public fun delete(
        request: HttpServletRequest,
        module: String,
        entity: String,
        one: (BulkItem) -> String?,
    ): BulkResponse = run(request, module, entity, "delete-many") { item, _ -> one(item) }

    /** `change-many`: [one] applies `set`, a JSON merge patch, to the record of an item and answers its new version. */
    public fun change(
        request: HttpServletRequest,
        module: String,
        entity: String,
        one: (BulkItem, Map<String, Any?>) -> String,
    ): BulkResponse = run(request, module, entity, "change-many", one)

    /** `restore-many`: [one] restores the deleted record of an item and answers the version it has now. */
    public fun restore(
        request: HttpServletRequest,
        module: String,
        entity: String,
        one: (BulkItem) -> String,
    ): BulkResponse = run(request, module, entity, "restore-many") { item, _ -> one(item) }

    private fun run(
        request: HttpServletRequest,
        module: String,
        entity: String,
        action: String,
        one: (BulkItem, Map<String, Any?>) -> String?,
    ): BulkResponse {
        checkOperation(module, entity, action, request)
        val (items, set) = bodies.read(request)
        val unit = unitOfWork()
        val response =
            unit.runBatch({ answer: BulkResponse -> answer.errors.isEmpty() }) { batch ->
                val done = mutableListOf<BulkItem>()
                val errors = mutableListOf<Pair<Int, Refusal>>()
                items.forEachIndexed { index, item ->
                    val refused = attempt(set.keys) { done += BulkItem(item.id, batch.item { one(item, set) }) }
                    errors += refused.map { index + 1 to it }
                }
                if (errors.isEmpty()) {
                    // Outside the items: the entry and the claim of an Idempotency-Key belong to the request.
                    unit.run { outbox -> audit()?.recordMany(outbox, module, entity, action, done.size) }
                    BulkResponse(done.size, done, emptyList())
                } else {
                    BulkResponse(
                        0,
                        emptyList(),
                        localized(errors.take(MAX_ERRORS), items, request),
                        true.takeIf { errors.size > MAX_ERRORS },
                    )
                }
            }
        // Nothing was kept, but the claim of an Idempotency-Key still has to be saved so that this answer can be stored.
        if (response.errors.isNotEmpty()) unit.run { }
        return response
    }

    // What one record was refused for; nothing when [work] did it. Anything but a refusal of the record is the request's.
    private fun attempt(
        fields: Set<String>,
        work: () -> Unit,
    ): List<Refusal> =
        try {
            work()
            emptyList()
        } catch (invalid: ValidationException) {
            invalid.items.map { Refusal(field(it.location, fields), it.code, it.arguments) }
        } catch (
            @Suppress("SwallowedException") violation: UniqueViolationException,
        ) {
            listOf(Refusal(null, DUPLICATE))
        } catch (
            @Suppress("SwallowedException") changed: ConcurrencyConflictException,
        ) {
            listOf(Refusal(null, PlatformErrors.PRECONDITION_FAILED.code))
        } catch (refused: EolentException) {
            if (refused.type.status !in CLIENT_ERRORS) throw refused
            // A record that the caller sees but may not write answers as one that is not there (section 3).
            val hidden = refused.type.status == NOT_FOUND || refused.type.code == PlatformErrors.FORBIDDEN.code
            listOf(
                if (hidden) {
                    Refusal(null, PlatformErrors.NOT_FOUND.code)
                } else {
                    Refusal(null, refused.type.code, refused.arguments)
                },
            )
        }

    // The property of set that a JSON Pointer of the update is about, when set carries it.
    private fun field(
        location: ProblemLocation,
        fields: Set<String>,
    ): String? {
        val pointer = (location as? ProblemLocation.Pointer)?.pointer ?: return null
        val name =
            pointer
                .removePrefix("/")
                .substringBefore('/')
                .replace("~1", "/")
                .replace("~0", "~")
        return fields.firstOrNull { it.equals(name, ignoreCase = true) }
    }

    // What the handler's mark, the manifest and the caller must agree on; a mistake here would leave a permission unchecked.
    private fun checkOperation(
        module: String,
        entity: String,
        action: String,
        request: HttpServletRequest,
    ) {
        val operation = EolentRequestFilter.operationOf(request)
        val name = action.split('-').joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }
        check(operation?.operationId?.endsWith(name) == true && operation.alsoRequires.isNotEmpty()) {
            "$action of $entity must be answered by the operation <module><Plural>$name, with alsoRequires naming the " +
                "permission of the operation for one record."
        }
        check(modules.find(module)?.entities?.any { it.name == entity && it.bulk } == true) {
            "The entity $entity of the module \"$module\" does not declare bulk in the manifest."
        }
    }

    private fun localized(
        errors: List<Pair<Int, Refusal>>,
        items: List<BulkItem>,
        request: HttpServletRequest,
    ): List<BulkRowError> {
        val context = localizer.context(request.getHeader("Accept-Language"), TenantContext.currentTenantId, cultures)
        return errors.map { (row, error) ->
            // Not found has no detail: nothing may tell its cases apart.
            val detail =
                if (error.code == PlatformErrors.NOT_FOUND.code) {
                    null
                } else {
                    localizer.localize("${error.code}.Detail", context, error.arguments)?.text
                }
            BulkRowError(row, items[row - 1].id, error.code.value, error.field, detail)
        }
    }

    public companion object {
        /** The most records of a request when the operator sets no limit. */
        public const val DEFAULT_MAX_RECORDS: Int = 200

        /** The highest limit the operator may set. */
        public const val HIGHEST_MAX_RECORDS: Int = 1000

        /** The most items of `errors` in an answer. */
        public const val MAX_ERRORS: Int = 1000

        private const val NOT_FOUND = 404
        private val CLIENT_ERRORS = 400..499
        private val DUPLICATE = ErrorCode("Eolent.Duplicate")
    }
}
