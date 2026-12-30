package com.eolentislabs.eolent.kernel.json

import tools.jackson.databind.JacksonModule
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.module.SimpleModule
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KMutableProperty
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter

/**
 * Keeps the name of a Kotlin property that starts with `is`: `val isOpen: Boolean?` is `isOpen` in JSON. Its getter is the
 * method `isOpen()`, which Jackson reads as a Java bean's property `open`. A function `isOpen()` that is no property, and
 * a Java class, keep Jackson's rule; `@JsonProperty` wins over this.
 */
public object KotlinIsPropertyNames : NopAnnotationIntrospector() {
    private const val PREFIX = "is"

    /** Registered with the application's mapper, with the one the OpenAPI description is made with, and with that of event data. */
    public fun module(): JacksonModule =
        object : SimpleModule("eolent-kotlin-is-property-names") {
            override fun setupModule(context: SetupContext) {
                super.setupModule(context)
                context.insertAnnotationIntrospector(KotlinIsPropertyNames)
            }
        }

    // By class: the accessors of its own `is` properties, and the property each belongs to.
    private val accessors = ConcurrentHashMap<Class<*>, Map<Method, String>>()

    override fun findImplicitPropertyName(
        config: MapperConfig<*>,
        member: AnnotatedMember,
    ): String? {
        val method = (member as? AnnotatedMethod)?.annotated ?: return null
        if (!method.name.startsWith(PREFIX) && !method.name.startsWith("set")) return null
        val owner = method.declaringClass
        if (!owner.isAnnotationPresent(Metadata::class.java)) return null
        return accessors.computeIfAbsent(owner, ::accessorsOf)[method]
    }

    private fun accessorsOf(owner: Class<*>): Map<Method, String> =
        try {
            owner.kotlin.declaredMemberProperties
                .filter { isPrefixed(it.name) }
                .flatMap { property ->
                    listOfNotNull(property.javaGetter, (property as? KMutableProperty<*>)?.javaSetter).map { it to property.name }
                }.toMap()
        } catch (
            // A class Kotlin reflection cannot read (a synthetic one, a file facade) keeps Jackson's names.
            @Suppress("TooGenericExceptionCaught") _: RuntimeException,
        ) {
            emptyMap()
        } catch (_: KotlinReflectionNotSupportedError) {
            emptyMap()
        }

    // `isOpen`, not `issue`: Kotlin names the getter after the property only then.
    private fun isPrefixed(name: String): Boolean =
        name.length > PREFIX.length && name.startsWith(PREFIX) && !name[PREFIX.length].isLowerCase()

    @Suppress("unused")
    private fun readResolve(): Any = KotlinIsPropertyNames
}
