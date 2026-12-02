package com.eolentislabs.eolent.web.openapi

import com.eolentislabs.eolent.kernel.tenancy.Tenancy
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.IdempotencyFilter
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListQueryParser
import com.eolentislabs.eolent.web.security.OperationRegistry
import com.eolentislabs.eolent.web.security.OperationRequirements
import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.media.ArraySchema
import io.swagger.v3.oas.models.media.BooleanSchema
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.IntegerSchema
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.responses.ApiResponses
import io.swagger.v3.oas.models.security.SecurityRequirement
import io.swagger.v3.oas.models.security.SecurityScheme
import org.springdoc.core.customizers.GlobalOpenApiCustomizer
import org.springdoc.core.customizers.OperationCustomizer
import org.springframework.web.method.HandlerMethod

/**
 * The OpenAPI profile of hub `spec/api-conventions.md` and `spec/error-format.md` section 7, written into the
 * description that springdoc generates. Each operation marked with
 * [com.eolentislabs.eolent.web.security.EolentOperation] gets, from its manifest entry:
 *
 * - its `operationId` and the module's manifest name as its tag
 * - `x-eolent-tenancy`, `x-eolent-permission` and `x-eolent-feature`
 * - `security: bearerAuth` when it needs a caller
 * - the `Idempotency-Key` and the required `If-Match` headers where it declares them
 * - for a list ([EolentList]), the parameters and the `x-eolent-filterable`, `x-eolent-sortable` and
 *   `x-eolent-searchable` extensions
 * - the problem details answers it adds to the framework-wide ones (`400`, and `412`, `422`, `428` where they apply)
 */
public class EolentOperationCustomizer(
    private val registry: OperationRegistry,
) : OperationCustomizer {
    override fun customize(
        operation: Operation,
        handlerMethod: HandlerMethod,
    ): Operation {
        val requirements = registry.requirementsOf(handlerMethod) ?: return operation
        operation.operationId = requirements.operationId
        operation.tags = listOf(requirements.module)
        operation.addExtension("x-eolent-tenancy", if (requirements.tenancy == Tenancy.NONE) "none" else "tenantScoped")
        requirements.permission?.let { operation.addExtension("x-eolent-permission", it.toString()) }
        requirements.feature?.let { operation.addExtension("x-eolent-feature", it.toString()) }
        operation.security = if (requirements.needsCaller) listOf(SecurityRequirement().addList(BEARER, emptyList())) else emptyList()
        // Read before the headers are added: a 400 comes from the operation's own query and body, or a malformed key.
        val input = !operation.parameters.isNullOrEmpty() || operation.requestBody != null
        headers(operation, requirements)
        handlerMethod.getMethodAnnotation(EolentList::class.java)?.let { list(operation, it) }
        problems(operation, requirements, input || handlerMethod.hasMethodAnnotation(EolentList::class.java))
        return operation
    }

    private fun headers(
        operation: Operation,
        requirements: OperationRequirements,
    ) {
        if (requirements.idempotent) {
            operation.addParametersItem(
                Parameter()
                    .name(IdempotencyFilter.HEADER)
                    .`in`("header")
                    .description("Repeats the original result for a repeated request with the same key and the same body")
                    .schema(StringSchema().maxLength(MAX_KEY_LENGTH)),
            )
        }
        if (requirements.ifMatch) {
            operation.addParametersItem(
                Parameter()
                    .name("If-Match")
                    .`in`("header")
                    .required(true)
                    .description("The resource's version as a strong entity tag: \"<version>\"")
                    .schema(StringSchema()),
            )
        }
    }

    private fun list(
        operation: Operation,
        spec: EolentList,
    ) {
        operation.addExtension("x-eolent-filterable", spec.filters.map { it.name })
        operation.addExtension("x-eolent-sortable", spec.sortable.toList())
        operation.addExtension("x-eolent-searchable", spec.searchable)
        val limit = IntegerSchema().minimum(1.toBigDecimal()).maximum(ListQueryParser.MAX_LIMIT.toBigDecimal())
        limit.setDefault(ListQueryParser.DEFAULT_LIMIT)
        query(operation, "limit", limit)
        query(operation, "cursor", StringSchema())
        query(operation, "sort", StringSchema(), "Comma-separated properties of x-eolent-sortable; a leading - sorts descending")
        query(operation, "includeTotal", BooleanSchema().also { it.setDefault(false) })
        if (spec.searchable) query(operation, "q", StringSchema(), "Free-text search")
        for (filter in spec.filters) {
            query(operation, "filter[${filter.name}]", StringSchema(), "Any of these comma-separated values")
            if (filter.range) {
                RANGES.forEach { query(operation, "filter[${filter.name}][$it]", schemaOf(filter)) }
            }
        }
    }

    private fun query(
        operation: Operation,
        name: String,
        schema: Schema<*>,
        description: String? = null,
    ) {
        operation.addParametersItem(
            Parameter()
                .name(name)
                .`in`("query")
                .schema(schema)
                .description(description),
        )
    }

    private fun problems(
        operation: Operation,
        requirements: OperationRequirements,
        input: Boolean,
    ) {
        val responses = operation.responses ?: ApiResponses().also { operation.responses = it }
        val statuses =
            buildList {
                // A malformed Idempotency-Key is a 400 as well; a missing or stale If-Match is 428 or 412, below.
                if (input || requirements.idempotent) add("400")
                if (requirements.idempotent) add("422")
                if (requirements.ifMatch) addAll(listOf("412", "428"))
            }
        for (status in statuses) {
            if (responses.containsKey(status)) continue
            responses.addApiResponse(
                status,
                ApiResponse()
                    .description("Problem details")
                    .content(Content().addMediaType(PROBLEM_JSON, MediaType().schema(Schema<Any>().`$ref`(PROBLEM_REF)))),
            )
        }
    }

    private fun schemaOf(filter: ListFilter): Schema<*> =
        when (filter.type) {
            ListFilterType.DATE_TIME -> StringSchema().format("date-time")
            ListFilterType.INTEGER -> IntegerSchema().format("int64")
            ListFilterType.UUID -> StringSchema().format("uuid")
            else -> StringSchema()
        }

    internal companion object {
        const val BEARER = "bearerAuth"
        const val PROBLEM = "Problem"
        const val PROBLEM_REF = "#/components/schemas/Problem"
        const val PROBLEM_JSON = "application/problem+json"
        private const val MAX_KEY_LENGTH = 255
        private val RANGES = listOf("gte", "gt", "lte", "lt")
    }
}

/** The parts of the description that every operation shares: the `bearerAuth` scheme and the `Problem` schema. */
public class EolentOpenApiCustomizer : GlobalOpenApiCustomizer {
    override fun customise(openApi: OpenAPI) {
        val components = openApi.components ?: Components().also { openApi.components = it }
        components.addSecuritySchemes(EolentOperationCustomizer.BEARER, SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer"))
        components.addSchemas(EolentOperationCustomizer.PROBLEM, problem())
    }

    // spec/error-format.md sections 1 and 4.
    private fun problem(): Schema<*> {
        val item =
            ObjectSchema()
                .addProperty("code", StringSchema())
                .addProperty("pointer", StringSchema())
                .addProperty("parameter", StringSchema())
                .addProperty("detail", StringSchema())
                .required(listOf("code"))
        return ObjectSchema()
            .addProperty("type", StringSchema().format("uri"))
            .addProperty("title", StringSchema())
            .addProperty("status", IntegerSchema())
            .addProperty("detail", StringSchema())
            .addProperty("instance", StringSchema())
            .addProperty("code", StringSchema())
            .addProperty("traceId", StringSchema())
            .addProperty("errors", ArraySchema().items(item))
            .addProperty("errorsTruncated", BooleanSchema())
            .required(listOf("type", "title", "status", "code", "traceId"))
    }
}
