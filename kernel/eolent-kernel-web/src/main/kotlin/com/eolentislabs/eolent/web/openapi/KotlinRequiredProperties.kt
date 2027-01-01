package com.eolentislabs.eolent.web.openapi

import com.eolentislabs.eolent.kernel.json.JsonField
import com.fasterxml.jackson.annotation.JsonInclude
import io.swagger.v3.core.converter.AnnotatedType
import io.swagger.v3.core.converter.ModelConverter
import io.swagger.v3.core.converter.ModelConverterContext
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.Schema
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import kotlin.reflect.KParameter
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.primaryConstructor

/**
 * Marks a property of a request body that a client must send, although its Kotlin type is nullable: the type is nullable
 * only so that a missing value reaches the validation and is reported as an item at its pointer, instead of failing the
 * whole body. The description shows the property as required and not null.
 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class ApiRequired

/**
 * Marks an optional property that is never written as null: it is left out instead (`@JsonInclude(NON_NULL)`). The
 * description shows it as optional and not null.
 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class ApiNotNull

/**
 * Gives the schema of a Kotlin class the required properties a client sees: every constructor parameter without a default
 * value is required (it is always written, `null` included), one with a default is optional, and so is a nullable one that is left
 * out when it is null (`@JsonInclude(NON_NULL)`), as in the description of
 * the C# implementation that the frontend kit is generated from. [ApiRequired] makes a nullable parameter required and
 * not null, [ApiNotNull] only not null.
 */
public class KotlinRequiredProperties : ModelConverter {
    /**
     * The [ApiRequired] properties of each schema, by schema name: springdoc marks a Kotlin nullable property nullable
     * after the converters run, so [EolentOpenApiCustomizer] takes the null away at the end.
     */
    internal val notNull: MutableMap<String, Set<String>> = java.util.concurrent.ConcurrentHashMap()

    override fun resolve(
        type: AnnotatedType,
        context: ModelConverterContext,
        chain: Iterator<ModelConverter>,
    ): Schema<*>? {
        // A JSON field is an object of any shape (hub spec/api-conventions.md section 4), not its Kotlin class.
        if (rawClass(type.type) == JsonField::class.java) return ObjectSchema().additionalProperties(true).types(setOf("object"))
        val schema = if (chain.hasNext()) chain.next().resolve(type, context, chain) else null
        val raw = rawClass(type.type) ?: return schema
        if (!raw.isAnnotationPresent(Metadata::class.java)) return schema
        val target = schema?.`$ref`?.let { context.definedModels[it.substringAfterLast('/')] } ?: schema
        val properties = target?.properties ?: return schema
        // A class Kotlin reflection cannot read (a synthetic or a Java-only one) keeps what the generator made.
        val parameters = parametersOf(raw)?.filter { it.name in properties } ?: return schema
        val apiRequired = parameters.filter { it.findAnnotation<ApiRequired>() != null }.mapNotNull { it.name }.toSet()
        val apiNotNull = parameters.filter { it.findAnnotation<ApiNotNull>() != null }.mapNotNull { it.name }.toSet()
        val omitted = parameters.filter { it.name != null && omittedWhenNull(raw, it) }.mapNotNull { it.name }.toSet()
        val required = parameters.filter { !it.isOptional }.mapNotNull { it.name }.toSet() - omitted + apiRequired
        target.required = required.sorted().ifEmpty { null }
        // A reference names the component; a schema resolved in place (a response declared by an annotation) is named
        // after its class, as springdoc names the component.
        val name = schema?.`$ref`?.substringAfterLast('/') ?: target.name ?: raw.simpleName
        if ((apiRequired + apiNotNull).isNotEmpty()) notNull[name] = apiRequired + apiNotNull
        return schema
    }

    /**
     * A nullable property that is left out of the answer when it is null (`@JsonInclude(NON_NULL)` on the property or on its
     * class, or `NON_EMPTY`) is not always written, so it is not required (hub `spec/api-conventions.md` section 4). Its type
     * keeps null: another implementation may write it as null.
     */
    private fun omittedWhenNull(
        raw: Class<*>,
        parameter: KParameter,
    ): Boolean {
        if (!parameter.type.isMarkedNullable) return false
        val own =
            parameter.findAnnotation<JsonInclude>()
                ?: runCatching { raw.getDeclaredField(parameter.name).getAnnotation(JsonInclude::class.java) }.getOrNull()
        val inclusion = (own ?: raw.getAnnotation(JsonInclude::class.java))?.value
        return inclusion == JsonInclude.Include.NON_NULL || inclusion == JsonInclude.Include.NON_EMPTY
    }

    private fun parametersOf(raw: Class<*>): List<KParameter>? =
        try {
            raw.kotlin.primaryConstructor?.parameters
        } catch (
            @Suppress("TooGenericExceptionCaught") _: RuntimeException,
        ) {
            null
        }

    override fun isOpenapi31(): Boolean = true

    private fun rawClass(type: Type?): Class<*>? =
        when (type) {
            is Class<*> -> type

            is ParameterizedType -> type.rawType as? Class<*>

            null -> null

            // A Jackson JavaType, whichever Jackson made it: read its raw class by name.
            else -> runCatching { type.javaClass.getMethod("getRawClass").invoke(type) as? Class<*> }.getOrNull()
        }
}
