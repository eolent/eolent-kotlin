package com.eolentislabs.eolent.cli

import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path

/**
 * A record of an add-on that a field may name: `ref=Parties.Company`. The backend keeps a plain guid, with no check of
 * the row (hub ADR 0009); the entity's definition names the target, and the screens show the name and pick it through
 * the add-on's API. The .NET command line keeps the same table (`AddOnReference.cs`): a change goes to both.
 */
internal data class AddOnReference(
    val module: String,
    val entity: String,
    val plural: String,
    val apiPath: String,
    val idParam: String,
    val display: String,
    /** Where the Read permission is not `<module>.<plural>.Read`. */
    val readPermission: String? = null,
    /** False where one record has no page of its own. */
    val page: Boolean = true,
    /** True where the list answers every row and takes no search. */
    val whole: Boolean = false,
) {
    val name: String = "$module.$entity"

    /** The target in `references` of an entity definition. */
    fun describe(node: ObjectNode) {
        node
            .put("entity", entity)
            .put("module", module)
            .put("apiPath", apiPath)
            .put("idParam", idParam)
            .put("display", display)
            .put("plural", plural)
        readPermission?.let { node.put("readPermission", it) }
        if (!page) node.put("page", false)
        if (whole) node.put("whole", true)
    }

    companion object {
        /** The first @eolent/web whose screens read a record of an add-on. */
        const val FIRST_WEB = "0.2.0-alpha.21"

        val KNOWN: Map<String, AddOnReference> =
            listOf(
                AddOnReference("Parties", "Company", "Companies", "companies", "companyId", "name"),
                AddOnReference(
                    "Invoicing",
                    "Product",
                    "Products",
                    "products",
                    "productId",
                    "name",
                    readPermission = "Invoicing.Catalog.Read",
                    page = false,
                    whole = true,
                ),
            ).associateBy { it.name }

        /** Why the fields of [entity] cannot name what they name in the module, or null; [screens] is `--ui`. */
        fun problem(
            root: Path,
            hasEntity: (String) -> Boolean,
            entity: String,
            fields: List<EntityField>,
            screens: Boolean,
        ): String? {
            for (field in fields) {
                val target = field.addOn?.let { KNOWN.getValue(it) } ?: continue
                if (target.entity == entity || hasEntity(target.entity)) {
                    return "${field.name} is ref=${target.name}, and the module has an entity ${target.entity} of its own: " +
                        "one definition cannot name both. Give one of them another name"
                }
                if (screens && !installed(root, target.module)) {
                    return "--ui shows ${field.name} by its name, which it reads from the add-on ${target.module}, and no " +
                        "build file of the application names eolent-${target.module.lowercase()}: add the add-on first, " +
                        "or leave out --ui"
                }
            }
            return null
        }

        // The application depends on the add-on in a build file of its own or in the version catalog.
        private fun installed(
            root: Path,
            module: String,
        ): Boolean {
            val artifact = "eolent-${module.lowercase()}"
            return Files.walk(root, BUILD_DEPTH).use { files ->
                files
                    .filter { it.fileName.toString().let { name -> name.endsWith(".gradle.kts") || name.endsWith(".versions.toml") } }
                    .anyMatch { artifact in Files.readString(it) }
            }
        }

        private const val BUILD_DEPTH = 4
    }
}
