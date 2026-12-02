package com.eolentislabs.eolent.kernel.localization

import com.eolentislabs.eolent.kernel.manifest.ModuleManifest

/** The messages of one module: its resource files and the culture that has every key the manifest names. */
public class ModuleMessages(
    /** The module's PascalCase prefix, or `Eolent` for the platform. */
    public val prefix: String,
    public val defaultCulture: String,
    files: List<ResourceFile>,
) {
    public val files: List<ResourceFile> = files.toList()

    public companion object {
        /**
         * The messages of [manifest] from [files], checked as hub `spec/localization.md` section 4 requires; a module with
         * no `localization` block has none.
         *
         * @throws ResourceException a rule does not hold; every problem is listed.
         */
        public fun of(
            manifest: ModuleManifest,
            files: List<ResourceFile>,
        ): ModuleMessages {
            val problems = ResourceChecks.check(manifest, files)
            if (problems.isNotEmpty()) throw ResourceException("module \"${manifest.name}\"", problems)
            return ModuleMessages(manifest.pascalName, manifest.localization?.defaultCulture ?: "en", files)
        }
    }
}

/** The rules of hub `spec/localization.md` sections 3 and 4 between a manifest and its resource files. */
internal object ResourceChecks {
    fun check(
        manifest: ModuleManifest,
        files: List<ResourceFile>,
    ): List<String> {
        val localization = manifest.localization
        val titleKeys = titleKeys(manifest)
        if (localization == null) {
            val needsBlock = titleKeys.isNotEmpty() || manifest.errors.isNotEmpty() || files.isNotEmpty()
            return listOfNotNull(
                "names titleKey values, declares errors or has resource files, so it needs a localization block".takeIf { needsBlock },
            )
        }
        val problems = checkFiles(localization.defaultCulture, localization.resources.map(ResourceFile::cultureOf), files).toMutableList()
        val default = files.firstOrNull { it.culture == localization.defaultCulture } ?: return problems
        problems += checkKeys(manifest.pascalName + ".", default, files)
        titleKeys
            .filter {
                it !in default.messages
            }.forEach { problems += "the titleKey \"$it\" has no message in ${default.culture}.json" }
        problems += checkErrors(manifest, default, files)
        return problems
    }

    private fun titleKeys(manifest: ModuleManifest): List<String> {
        val ui = manifest.ui ?: return emptyList()
        return (ui.routes.mapNotNull { it.titleKey } + ui.menu.map { it.titleKey }).distinct()
    }

    private fun checkFiles(
        defaultCulture: String,
        listed: List<String>,
        files: List<ResourceFile>,
    ): List<String> =
        buildList {
            if (defaultCulture !in listed) add("the defaultCulture file $defaultCulture.json is not listed in resources")
            // spec/localization.md section 3: the defaultCulture and the file name use the same spelling, compared exactly.
            if (files.none { it.culture == defaultCulture }) {
                val spelled = files.firstOrNull { it.culture.equals(defaultCulture, ignoreCase = true) }
                add(
                    if (spelled == null) {
                        "the defaultCulture file $defaultCulture.json is missing"
                    } else {
                        "the defaultCulture is \"$defaultCulture\" but its file is ${spelled.culture}.json; the spelling must be the same"
                    },
                )
            }
            files.map { it.culture }.filter { it !in listed }.forEach { add("the file $it.json is not listed in resources") }
            files
                .groupBy { it.culture.lowercase() }
                .filterValues { it.size > 1 }
                .values
                .forEach { same -> add("two files for the culture ${same.first().culture}") }
        }

    private fun checkKeys(
        prefix: String,
        default: ResourceFile,
        files: List<ResourceFile>,
    ): List<String> =
        files.flatMap { file ->
            file.messages.keys.flatMap { key ->
                listOfNotNull(
                    "${file.culture}: the key \"$key\" does not begin with \"$prefix\"".takeIf { !key.startsWith(prefix) },
                    "${file.culture}: the key \"$key\" is not in the defaultCulture file".takeIf { key !in default.messages },
                )
            }
        }

    private fun checkErrors(
        manifest: ModuleManifest,
        default: ResourceFile,
        files: List<ResourceFile>,
    ): List<String> =
        manifest.errors.flatMap { error ->
            val title = "the error ${error.code} has no ${error.code}.Title message".takeIf { "${error.code}.Title" !in default.messages }
            val arguments =
                files.flatMap { file ->
                    val detail = file.messages["${error.code}.Detail"] ?: return@flatMap emptyList()
                    (MessageSyntax.arguments(detail) - error.arguments.toSet()).map {
                        "${file.culture}: ${error.code}.Detail uses the argument \"$it\", which the manifest does not list"
                    }
                }
            listOfNotNull(title) + arguments
        }
}
