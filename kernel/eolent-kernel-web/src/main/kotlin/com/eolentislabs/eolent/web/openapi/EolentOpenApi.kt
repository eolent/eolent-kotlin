package com.eolentislabs.eolent.web.openapi

import com.eolentislabs.eolent.kernel.errors.Confirmations
import com.eolentislabs.eolent.kernel.tenancy.Tenancy
import com.eolentislabs.eolent.web.api.BulkType
import com.eolentislabs.eolent.web.api.ContentLanguageParameter
import com.eolentislabs.eolent.web.api.EolentBulk
import com.eolentislabs.eolent.web.api.EolentContentLanguage
import com.eolentislabs.eolent.web.api.EolentImported
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.EolentWarns
import com.eolentislabs.eolent.web.api.HistoryQuery
import com.eolentislabs.eolent.web.api.IdempotencyFilter
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListQueryParser
import com.eolentislabs.eolent.web.api.RecordHistoryEndpoints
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
import io.swagger.v3.oas.models.media.NumberSchema
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.parameters.RequestBody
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
 * - `x-eolent-imported` for a read of imported records ([EolentImported])
 * - `security: bearerAuth` when it needs a caller
 * - the `Idempotency-Key` and the required `If-Match` headers where it declares them
 * - for a list ([EolentList]), the parameters and the `x-eolent-filterable`, `x-eolent-sortable` and
 *   `x-eolent-searchable` extensions
 * - the problem details answers where they can occur: `400` for input, a list or a tenant, `401` for a caller, `403` for
 *   a permission, a feature or a tenant, `404` for a path parameter, `412` and `428` for `If-Match`, `422` and `503` for
 *   `Idempotency-Key` (the statuses the C# implementation describes, so the frontend kit sees the same)
 * - `application/json` as the media type of its success bodies
 */
public class EolentOperationCustomizer(
    private val registry: OperationRegistry,
) : OperationCustomizer {
    @Suppress("CyclomaticComplexMethod") // One branch per thing an operation may declare.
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
        // The handler of an import reads the body itself, to answer a body that is wrong as a whole in one shape.
        if (requirements.dryRunUnkeyed) operation.requestBody = importBody()
        handlerMethod.getMethodAnnotation(EolentBulk::class.java)?.let { operation.requestBody = bulkBody(it) }
        operation.security = if (requirements.needsCaller) listOf(SecurityRequirement().addList(BEARER, emptyList())) else emptyList()
        // Read before the headers are added: a 400 comes from the operation's own query and body, or a malformed key.
        val input = !operation.parameters.isNullOrEmpty() || operation.requestBody != null
        val pathParameter = operation.parameters.orEmpty().any { it.`in` == "path" }
        headers(operation, requirements)
        if (handlerMethod.hasMethodAnnotation(EolentWarns::class.java)) confirmHeader(operation)
        if (handlerMethod.hasMethodAnnotation(EolentImported::class.java)) operation.addExtension("x-eolent-imported", true)
        handlerMethod.getMethodAnnotation(EolentList::class.java)?.let { list(operation, it) }
        val translated = handlerMethod.getMethodAnnotation(EolentList::class.java)?.translated == true
        if (translated || handlerMethod.hasMethodAnnotation(EolentContentLanguage::class.java)) {
            query(operation, ContentLanguageParameter.NAME, StringSchema(), "A content language to answer in, as `localized`")
        }
        val history = handlerMethod.methodParameters.any { it.parameterType == HistoryQuery::class.java }
        if (history) history(operation)
        json(operation)
        val query = history || handlerMethod.hasMethodAnnotation(EolentList::class.java)
        problems(operation, requirements, input || query, pathParameter)
        return operation
    }

    private fun importBody(): RequestBody =
        RequestBody()
            .required(true)
            .content(
                Content().addMediaType(
                    JSON,
                    MediaType().schema(
                        ObjectSchema()
                            .addProperty("dryRun", BooleanSchema())
                            .addProperty("rows", ArraySchema().items(ObjectSchema()))
                            .required(listOf("dryRun", "rows")),
                    ),
                ),
            )

    // The handler of many records reads the body itself; what set may carry is narrower than any type of the module.
    private fun bulkBody(mark: EolentBulk): RequestBody {
        val item =
            ObjectSchema()
                .addProperty("id", StringSchema())
                .addProperty("version", StringSchema())
                .required(listOf("id", "version"))
        val body = ObjectSchema().addProperty("items", ArraySchema().items(item).minItems(1))
        body.required(listOf("items"))
        if (mark.set.isNotEmpty()) {
            val set = ObjectSchema()
            set.additionalProperties = false
            set.minProperties = 1
            for (property in mark.set) {
                val schema =
                    when (property.type) {
                        BulkType.STRING -> StringSchema()
                        BulkType.INTEGER -> IntegerSchema()
                        BulkType.NUMBER -> NumberSchema()
                        BulkType.BOOLEAN -> BooleanSchema()
                    }
                set.addProperty(property.name, schema)
            }
            body.addProperty("set", set).required(listOf("items", "set"))
        }
        return RequestBody().required(true).content(Content().addMediaType(JSON, MediaType().schema(body)))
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

    // A history has one order: the newest first, and only limit and cursor (hub spec/history.md section 3).
    private fun history(operation: Operation) {
        val limit = IntegerSchema().minimum(1.toBigDecimal()).maximum(ListQueryParser.MAX_LIMIT.toBigDecimal())
        limit.setDefault(RecordHistoryEndpoints.DEFAULT_LIMIT)
        query(operation, "limit", limit)
        query(operation, "cursor", StringSchema())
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

    // Spring writes the success bodies as JSON; springdoc cannot know it and says */*.
    private fun json(operation: Operation) {
        operation.responses?.forEach { (status, response) ->
            val content = response.content ?: return@forEach
            if (status.startsWith("2") && content.containsKey(ANY)) {
                val media = content.remove(ANY)
                content.addMediaType(JSON, media)
            }
        }
    }

    private fun problems(
        operation: Operation,
        requirements: OperationRequirements,
        input: Boolean,
        pathParameter: Boolean,
    ) {
        val responses = operation.responses ?: ApiResponses().also { operation.responses = it }
        for (status in problemStatuses(requirements, input || pathParameter, pathParameter)) {
            if (responses.containsKey(status)) continue
            responses.addApiResponse(
                status,
                ApiResponse()
                    .description("Problem details")
                    .content(Content().addMediaType(PROBLEM_JSON, MediaType().schema(Schema<Any>().`$ref`(PROBLEM_REF)))),
            )
        }
    }

    private fun problemStatuses(
        requirements: OperationRequirements,
        input: Boolean,
        pathParameter: Boolean,
    ): List<String> {
        val tenantScoped = requirements.tenancy == Tenancy.TENANT_SCOPED
        // A malformed Idempotency-Key is a 400 as well, and so is a missing tenant.
        val badRequest = input || requirements.idempotent || tenantScoped
        val gated = requirements.permission != null || requirements.feature != null
        return buildList {
            if (badRequest) add("400")
            if (requirements.needsCaller) add("401")
            if (gated || tenantScoped) add("403")
            if (pathParameter) add("404")
            if (requirements.ifMatch) addAll(listOf("412", "428"))
            if (requirements.dryRunUnkeyed) add("413")
            if (requirements.idempotent) addAll(listOf("422", "503"))
        }
    }

    private fun schemaOf(filter: ListFilter): Schema<*> =
        when (filter.type) {
            ListFilterType.DATE_TIME -> StringSchema().format("date-time")
            ListFilterType.INTEGER -> IntegerSchema().format("int64")
            ListFilterType.UUID -> StringSchema().format("uuid")
            ListFilterType.WHOLE_NUMBER -> IntegerSchema()
            ListFilterType.NUMBER -> NumberSchema()
            ListFilterType.DATE -> StringSchema().format("date")
            else -> StringSchema()
        }

    internal companion object {
        const val BEARER = "bearerAuth"
        const val PROBLEM = "Problem"
        const val PROBLEM_REF = "#/components/schemas/Problem"
        const val PROBLEM_JSON = "application/problem+json"
        private const val JSON = "application/json"
        private const val ANY = "*/*"
        private const val MAX_KEY_LENGTH = 255
        private val RANGES = listOf("gte", "gt", "lte", "lt")
    }
}

private fun confirmHeader(operation: Operation) {
    operation.addParametersItem(
        Parameter()
            .name(Confirmations.HEADER)
            .`in`("header")
            .description(
                "The keys of the warnings that a person confirmed, comma-separated: the confirm values of the errors " +
                    "of the refusal. Send them only after asking the person.",
            ).schema(StringSchema()),
    )
}

/** The parts of the description that every operation shares: the `bearerAuth` scheme and the `Problem` schema. */
public class EolentOpenApiCustomizer(
    private val kotlin: KotlinRequiredProperties? = null,
    /**
     * The `operationId`s the description leaves out: the host-only operations of a `single` deployment. Schemas only they
     * used stay among the components, unreferenced.
     */
    private val notOffered: Set<String> = emptySet(),
) : GlobalOpenApiCustomizer {
    private fun leaveOut(openApi: OpenAPI) {
        val paths = openApi.paths ?: return
        paths.values.forEach { item ->
            item
                .readOperationsMap()
                .filterValues { it.operationId in notOffered }
                .keys
                .forEach { item.operation(it, null) }
        }
        paths.entries.removeIf { it.value.readOperationsMap().isEmpty() }
    }

    override fun customise(openApi: OpenAPI) {
        leaveOut(openApi)
        val components = openApi.components ?: Components().also { openApi.components = it }
        // ApiRequired: required and not null, whatever the Kotlin type says.
        kotlin?.notNull?.forEach { (name, properties) ->
            val schema = components.schemas?.get(name) ?: return@forEach
            for (property in properties) {
                val target = schema.properties?.get(property) ?: continue
                target.types?.let { types -> target.types = types.filter { it != "null" }.toSet() }
                target.nullable = null
                // A property of a type that has no `type` of its own (a JSON node) is a `oneOf` with a null alternative.
                target.oneOf = target.oneOf?.filter { alternative -> alternative.types?.singleOrNull() != "null" }?.ifEmpty { null }
            }
        }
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
