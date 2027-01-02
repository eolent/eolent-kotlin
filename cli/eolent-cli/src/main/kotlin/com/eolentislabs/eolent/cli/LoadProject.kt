package com.eolentislabs.eolent.cli

import java.util.Locale

/** The files of the load project of an application (`loader/`), which `eolent load add` writes. */
internal class LoadProject(
    private val app: Application,
    private val writers: List<LoadEntity>,
) {
    // Two modules may have an entity of one name: then the module is part of what is named after it.
    private val twice =
        writers
            .groupBy { it.name }
            .filterValues { it.size > 1 }
            .keys

    private val pkg = "${app.pkg}.load"

    fun files(): Map<String, String> {
        val source = "$FOLDER/src/main/kotlin/${pkg.replace('.', '/')}"
        return mapOf(
            "$FOLDER/build.gradle.kts" to build(),
            "$source/LoadMain.kt" to main(),
            "$source/LoadWriters.kt" to writers(),
        )
    }

    private fun build(): String {
        val modules =
            writers
                .map { it.module.kebab }
                .distinct()
                .joinToString("\n") { """    implementation(project(":modules:$it:$it"))""" }
        return """
            |// The load program of this application (hub spec/load.md), written by `eolent load add`: run by a person or
            |// a build step, never by the web host.
            |plugins { application }
            |
            |dependencies {
            |    implementation(project(":"))
            |MODULES
            |    implementation(libs.eolent.kernel.load)
            |    implementation("org.springframework.boot:spring-boot-starter")
            |}
            |
            |application { mainClass = "$pkg.LoadMainKt" }
            |
            """.trimMargin().replace("MODULES", modules)
    }

    private fun main(): String =
        """
        |package $pkg
        |
        |import ${app.pkg}.${app.name}Application
        |import com.eolentislabs.eolent.load.LoadProgram
        |import kotlin.system.exitProcess
        |
        |// The application itself, with its modules and settings, listening on no port: the load writes through its use cases.
        |fun main(args: Array<String>): Unit =
        |    exitProcess(LoadProgram.run(args, ${app.name}Application::class.java, LoadWriters::class.java))
        |
        """.trimMargin()

    private fun writers(): String {
        // The load of a line has its request in the module: nothing of it is written here.
        val own = writers.filter { it.lineOf == null }
        val types =
            own
                .flatMap { entity -> entity.fields.mapNotNull { TYPES.getValue(it.type).import } }
                .distinct()
        val imports =
            (
                types +
                    "com.eolentislabs.eolent.load.LoadWriter" +
                    "org.springframework.context.annotation.Bean" +
                    "org.springframework.context.annotation.Configuration"
            ).sorted().joinToString("\n") { "import $it" }
        val head =
            """
            |package $pkg
            |
            |$imports
            |
            |// How each entity is written: its own create, so every rule of it holds. Written by `eolent load add`.
            |@Configuration(proxyBeanMethods = false)
            |class LoadWriters {
            |
            """.trimMargin()
        val requests = own.joinToString("") { "\n" + request(it) }
        return head + writers.joinToString("\n", transform = ::bean) + "}\n" + requests
    }

    private fun prefix(entity: LoadEntity): String = if (entity.name in twice) entity.module.pascal else ""

    private fun requestName(entity: LoadEntity): String =
        if (entity.lineOf == null) "${prefix(entity)}Create${entity.name}" else "${entity.module.pkg}.application.${entity.name}Load"

    private fun bean(entity: LoadEntity): String {
        val module = entity.module.pkg
        val request = requestName(entity)
        val function = (prefix(entity) + entity.name).replaceFirstChar { it.lowercase(Locale.ROOT) } + "LoadWriter"
        val line = entity.lineOf != null
        val lines =
            mutableListOf(
                "module = \"${entity.manifest}\"",
                "entity = \"${entity.name}\"",
                "recordType = $module.infrastructure.${entity.name}Row::class",
                "request = $request::class",
                if (line) {
                    "create = { request, _ -> useCase.create(request) }"
                } else {
                    "create = { request, _ -> useCase.create(request.body()).id }"
                },
            )
        if (entity.validates) {
            lines += if (line) "validate = { useCase.validate(it) }" else "validate = { useCase.validateCreate(it.body()) }"
        }
        if (entity.updates) {
            lines +=
                if (line) {
                    "update = { request, record -> useCase.update(record.id, request) }"
                } else {
                    "update = { request, record -> useCase.update(record.id.toString(), request.body()) {} }"
                }
        }
        if (entity.deletes) lines += "delete = { id -> useCase.delete(id.toString()) {} }"
        val useCase = if (line) "${entity.name}Loading" else entity.plural
        return "    @Bean\n" +
            "    fun $function(useCase: $module.application.$useCase): LoadWriter<$request> =\n" +
            "        LoadWriter(\n" +
            lines.joinToString("") { "            $it,\n" } +
            "        )\n"
    }

    // The create takes a body as the API would: a field with a default that is left empty is left out.
    private fun request(entity: LoadEntity): String {
        val properties =
            entity.fields.joinToString("") {
                "    val ${it.name}: ${TYPES.getValue(it.type).name}${if (it.required) "" else "?"},\n"
            }
        val puts =
            entity.fields.joinToString("") { field ->
                val type = TYPES.getValue(field.type)
                val value =
                    when {
                        type.text == null -> field.name
                        field.required -> "${field.name}.${type.text}"
                        else -> "${field.name}?.${type.text}"
                    }
                // A field with a default that is left empty is not sent: the create gives it its default.
                if (field.defaulted && !field.required) {
                    val set = if (type.text == null) "it" else "it.${type.text}"
                    "            ${field.name}?.let { put(\"${field.name}\", $set) }\n"
                } else {
                    "            put(\"${field.name}\", $value)\n"
                }
            }
        val head = "data class ${requestName(entity)}("
        // A class without a property cannot be a data class, and a definition without a field has none.
        if (entity.fields.isEmpty()) {
            return "class ${requestName(entity)} {\n    fun body(): Map<String, Any?> = emptyMap()\n}\n"
        }
        return "$head\n$properties) {\n" +
            "    fun body(): Map<String, Any?> =\n" +
            "        buildMap {\n$puts        }\n" +
            "}\n"
    }

    /** A type of a definition: in Kotlin, its import, and how a value becomes the JSON value of a body. */
    internal class Type(
        val name: String,
        val import: String? = null,
        val text: String? = null,
    )

    internal companion object {
        const val FOLDER = "loader"

        val TYPES =
            mapOf(
                "string" to Type("String"),
                "int" to Type("Int"),
                "long" to Type("Long"),
                "decimal" to Type("BigDecimal", "java.math.BigDecimal"),
                "bool" to Type("Boolean"),
                "date" to Type("LocalDate", "java.time.LocalDate", "toString()"),
                "datetime" to Type("Instant", "java.time.Instant", "toString()"),
                "guid" to Type("UUID", "java.util.UUID", "toString()"),
                "secret" to Type("String"),
            )

        private val INCLUDE = "include(\":$FOLDER\")"

        /** The build's settings with the load project. */
        fun settings(text: String): String =
            if (INCLUDE in text) {
                text
            } else {
                text.trimEnd('\n', '\r') + "\n\n// The load program (eolent load add).\n$INCLUDE\n"
            }

        /** The version catalog with the load library; null when it has no line of an Eolent library to stand by. */
        fun catalog(text: String): String? {
            if (text.lines().any { it.startsWith("eolent-kernel-load ") }) return text
            val lines = text.split("\n")
            val at = lines.indexOfLast { it.startsWith("eolent-") && "version.ref" in it }
            if (at < 0) return null
            val end = if (lines[at].endsWith("\r")) "\r" else ""
            val line =
                "eolent-kernel-load = { module = \"com.eolentislabs.eolent:eolent-kernel-load\", version.ref = \"eolent\" }$end"
            return (lines.subList(0, at + 1) + line + lines.subList(at + 1, lines.size)).joinToString("\n")
        }
    }
}
