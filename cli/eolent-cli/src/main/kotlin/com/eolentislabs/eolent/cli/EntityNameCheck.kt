package com.eolentislabs.eolent.cli

import java.util.Locale

/**
 * The names of a new entity that the generated code cannot be built with. The entity is a class of its own name, and its
 * name and plural in camel case are variables; a class named like a type that the generated files use hides it or clashes
 * with its import.
 */
internal object EntityNameCheck {
    private val TAKEN =
        (
            "Any Boolean Int List Long Map Pair Set String Unit UUID Instant LocalDate BigDecimal Clock ChronoUnit " +
                "Entity Table Column Id Version Filter DynamicUpdate EntityManager RestController PathVariable RequestBody " +
                "GetMapping PostMapping PatchMapping DeleteMapping HttpServletRequest HttpServletResponse " +
                "ObjectNode JsonNodeFactory Outbox UnitOfWork IdGenerator AuditTrail AuditKind AuditChanges " +
                "ErrorCode ErrorType ModuleException NotFoundException UniqueViolationException EolentOperation EolentList " +
                "Cursor ListCursors ListFilter ListFilterType ListPage ListRequest TenantScopedEntity PersonOwnedEntity " +
                "DepartmentOwnedEntity OwnedFilters RecordOwnership RecordScopes DepartmentMembership RecordSecrets " +
                "SecretColumn TenantSeed SoftDeletable SoftDeletion SoftDeleteEndpoints SoftDeleteFilters " +
                "SoftDeleteOperations SoftDeleteTarget SoftDeleteViews"
        ).split(' ').toSet()

    /** The application's own object that the use cases read a request with. */
    private const val FIELDS = "Fields"

    /** Why [entity] with [plural] cannot be generated, or null. */
    fun problem(
        entity: String,
        plural: String,
    ): String? {
        val keyword =
            listOf(entity, plural).firstOrNull {
                it.replaceFirstChar { c -> c.lowercase(Locale.ROOT) } in
                    EntityField.KOTLIN_KEYWORDS
            }
        val used =
            when {
                entity in TAKEN -> entity

                // The use cases are a class of the plural's name.
                plural in TAKEN -> plural

                plural == FIELDS || entity == FIELDS -> FIELDS

                else -> null
            }
        return when {
            keyword != null -> {
                "the generated code would not build: ${keyword.replaceFirstChar { it.lowercase(Locale.ROOT) }} is a keyword of " +
                    "Kotlin and a variable would have that name; choose another name for $entity or its plural"
            }

            used != null -> {
                "the generated code would not build: it uses a class $used of its own, which the entity $entity (plural " +
                    "$plural) would clash with; choose another name"
            }

            else -> {
                null
            }
        }
    }
}
