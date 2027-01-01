package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import java.util.Locale

/** How a text of a row names a linked record (hub spec/import.md section 4). */
internal enum class ImportNameKind {
    /** The field that names a row. */
    TEXT,

    /** The unique key. */
    KEY,

    /** The code or the name of a lookup. */
    LOOKUP,
}

/** The property of a linked entity that a text in a row is matched with, and its Kotlin type. */
internal data class ImportName(
    val kind: ImportNameKind,
    val property: String,
    val type: String = "String",
    /** The key is unique within a parent only, so the same text may name several records. */
    val within: Boolean = false,
)

/** A property of the create request that holds the id of a record of the module; [name] is null when a row gives the id. */
internal data class ImportLink(
    val property: String,
    val target: String,
    val name: ImportName?,
    val self: Boolean,
) {
    /** The property of a row that names the record: the property without `Id`. */
    val text: String = property.removeSuffix("Id")
}

/** A property of the create request that is part of the key, with its Kotlin type. */
internal data class KeyPart(
    val name: String,
    val type: String,
)

/** The unique key: the property, the parent it is unique within, and whether it is the code of a lookup. */
internal data class ImportKeyShape(
    val field: KeyPart,
    val parent: KeyPart?,
    val lookup: Boolean = false,
)

/**
 * What the import of an entity is made of, read from the entity's own files, so that `import add` works for an entity that
 * an older command line generated and for one that a person has changed: the properties the create request reads, the
 * key the store finds rows by, the checks of the referred rows in the use cases, and the secrets.
 */
internal data class ImportShape(
    val entity: String,
    val plural: String,
    val path: String,
    val operationPrefix: String,
    val properties: List<String>,
    val secrets: List<String>,
    val key: ImportKeyShape?,
    val links: List<ImportLink>,
    /** Whether the use cases have `validateCreate` already; without it, it is added above `newRow`. */
    val validates: Boolean,
    /** What could not be read, for the person who runs the command. */
    val notes: List<String>,
    /** For an entity owned by a department whose rows may name it: the permission that lifts the rule for writing. */
    val departmentWriteAll: String? = null,
) {
    val named: List<ImportLink> get() = links.filter { it.name != null }

    val hasQueries: Boolean get() = key != null || named.isNotEmpty()
}

/** A shape, or why the entity cannot be imported. */
internal data class ImportRead(
    val shape: ImportShape?,
    val problem: String?,
)

/**
 * Reads an [ImportShape]. [read] gives the text of a file by its path under the application's root (with `\n` line
 * ends), or null; it sees the files that the command is about to write too.
 */
@Suppress("TooManyFunctions")
internal class ImportReader(
    private val module: ModuleNames,
    private val manifest: JsonNode,
    private val read: (String) -> String?,
) {
    fun source(
        layer: String,
        file: String,
    ): String = "modules/${module.kebab}/${module.kebab}-$layer/src/main/kotlin/${module.pkg.replace('.', '/')}/$layer/$file.kt"

    private fun refused(problem: String) = ImportRead(null, problem)

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    fun shape(entity: String): ImportRead {
        if (!Manifests.hasEntity(manifest, entity)) {
            return refused(
                "the module ${module.pascal} has no entity $entity: eolent entity add $entity --module ${module.pascal} first",
            )
        }
        val create =
            createOperation(entity) ?: return refused(
                "$entity has no create operation, and an import creates records through it " +
                    "(an entity made with --no-create cannot be imported)",
            )
        val plural =
            create["permission"]?.asString()?.split('.')?.getOrNull(1)
                ?: return refused("the create operation of $entity has no permission in module.json")
        val useCases = read(source("application", plural))
        val domain = read(source("domain", entity))
        if (useCases == null || domain == null || !CREATE.containsMatchIn(useCases)) {
            return refused(
                "$entity has no $plural.create(body: Map<String, Any?>) with the domain class $entity, as eolent entity add " +
                    "writes them: make the import by hand (an ImportAction bean and ImportEndpoints.run)",
            )
        }
        val validates = VALIDATE.containsMatchIn(useCases)
        val newRow = NEW_ROW.find(useCases)
        if (!validates && newRow == null) {
            return refused(
                "class $plural has no private fun newRow(body: Map<String, Any?>): add fun validateCreate(body: " +
                    "Map<String, Any?>) to it, which checks a create request as create does and writes nothing, and run this again",
            )
        }
        val reading = newRow?.let { useCases.substring(it.range.first).substringBefore("\n    }\n") } ?: useCases
        val secrets = SECRET.findAll(useCases).map { it.groupValues[1] }.toList()
        secrets.firstOrNull { Regex("""\bval $it: String,""").containsMatchIn(domain) }?.let {
            return refused("$it of $entity is a secret and required: a secret is never imported, so no row could be created")
        }
        val properties = (READ.findAll(reading).map { it.groupValues[1] }.toList() + secrets).distinct()
        val notes = mutableListOf<String>()
        val key = key(entity, plural, useCases, properties, notes)
        val links = links(entity, useCases, properties, notes)
        val department = department(entity, useCases, properties, links, notes)
        val prefix = create["operationId"].asString().removeSuffix("Create")
        return ImportRead(
            ImportShape(
                entity,
                plural,
                create["path"].asString(),
                prefix,
                properties,
                secrets,
                key,
                links,
                validates,
                notes,
                department,
            ),
            null,
        )
    }

    // An entity owned by a department: its use cases choose the department of a new row, and name the permission.
    private fun department(
        entity: String,
        useCases: String,
        properties: List<String>,
        links: List<ImportLink>,
        notes: MutableList<String>,
    ): String? {
        if ("departmentId" !in properties || links.any { it.property == "departmentId" }) return null
        val writeAll =
            WRITE_ALL
                .find(useCases)
                ?.groupValues
                ?.get(1)
                ?.takeIf { CHOOSES_DEPARTMENT.containsMatchIn(useCases) }
        if (writeAll == null) {
            notes += "departmentId: a row gives the department's id, as a create does"
        } else if (properties.any { it.equals("department", ignoreCase = true) }) {
            notes += "departmentId: $entity has a field department of its own, so a row gives the department's id"
            return null
        }
        return writeAll
    }

    private fun createOperation(entity: String): JsonNode? =
        manifest["operations"]?.firstOrNull {
            it["entity"]?.asString() == entity && it["method"]?.asString() == "POST" &&
                it["operationId"]?.asString().orEmpty().endsWith("Create") &&
                COLLECTION.matches(it["path"]?.asString().orEmpty())
        }

    private fun lookup(
        entity: String,
        useCases: String,
    ): Boolean = "class ${plural(entity)}StartingRows(" in useCases || DefinitionReader.isLookup(module, entity)

    private fun plural(entity: String): String = EntityDefinitions.pluralOf(manifest, entity)

    private fun store(entity: String): String? = read(source("infrastructure", "Jpa${entity}Store"))

    // The parameters of the store's findByKey: the parent's id first, when the key is unique within one.
    private fun findByKey(entity: String): List<KeyPart> =
        store(entity)
            ?.let { FIND_BY_KEY.find(it) }
            ?.groupValues
            ?.get(1)
            ?.let { parameters -> PARAMETER.findAll(parameters).map { KeyPart(it.groupValues[1], it.groupValues[2]) }.toList() }
            .orEmpty()

    private fun key(
        entity: String,
        plural: String,
        useCases: String,
        properties: List<String>,
        notes: MutableList<String>,
    ): ImportKeyShape? {
        if (lookup(entity, useCases)) {
            return ImportKeyShape(KeyPart("code", "String"), null, lookup = true).takeIf { "code" in properties }
        }
        val parts = findByKey(entity)
        if (parts.isEmpty()) {
            if ("KEY_CONSTRAINT" in useCases) {
                notes += "$plural has a unique key, but Jpa${entity}Store has no findByKey: no row is skipped by it"
            }
            return null
        }
        if (parts.any { it.name !in properties || it.type !in KEY_TYPES }) {
            notes += "the key of $entity has a property that a create does not take, so the import skips no row by it"
            return null
        }
        return ImportKeyShape(parts.last(), parts.dropLast(1).lastOrNull())
    }

    private fun links(
        entity: String,
        useCases: String,
        properties: List<String>,
        notes: MutableList<String>,
    ): List<ImportLink> {
        val found = linkedMapOf<String, String>()
        REQUIRED_CHECK.findAll(useCases).forEach { found[it.groupValues[2]] = it.groupValues[1] }
        OPTIONAL_CHECK.findAll(useCases).forEach { found[it.groupValues[1]] = it.groupValues[2] }
        return properties.mapNotNull { property ->
            val target = found[property] ?: return@mapNotNull null
            if (!property.endsWith("Id") || property.length <= 2) {
                notes += "$property links to a $target but does not end in Id, so a row gives the id"
                return@mapNotNull null
            }
            val text = property.removeSuffix("Id")
            val name = if (properties.any { it.equals(text, ignoreCase = true) }) null else named(target)
            if (name == null) {
                notes += "$property: a $target cannot be named by a text (it has no key and no text field that names it, " +
                    "or $text is a field of $entity), so a row gives its id in $property"
            } else if (name.within) {
                notes += "$property: the key of a $target is unique within its parent only, so a $text that several parents " +
                    "have is Eolent.Validation.Ambiguous; such a row gives the id"
            }
            ImportLink(property, target, name, self = target == entity)
        }
    }

    // How a row of the target is named: the code or name of a lookup, else its key, else the text its list filters by.
    private fun named(target: String): ImportName? {
        val plural = plural(target)
        val useCases = read(source("application", plural))
        if (useCases == null || store(target)?.contains("class ${target}Row(") != true) return null
        if (lookup(target, useCases)) return ImportName(ImportNameKind.LOOKUP, "name")
        val parts = findByKey(target)
        if (parts.isNotEmpty()) {
            val key = parts.last()
            return ImportName(ImportNameKind.KEY, key.name, key.type, within = parts.size > 1).takeIf { key.type in KEY_TYPES }
        }
        // The text the search finds, else the filter by it that a controller generated before has.
        val named =
            store(target)?.let { NAME_SEARCH.find(it) }
                ?: read(source("api", "${plural}Controller"))?.let { NAME_FILTER.find(it) }
        return named?.let { ImportName(ImportNameKind.TEXT, it.groupValues[1]) }
    }

    companion object {
        private val KEY_TYPES = setOf("String", "Int", "Long", "UUID")
        private val COLLECTION = Regex("""/api/v1/[a-z0-9-]+""")
        private val CREATE = Regex("""\bfun create\(body: Map<String, Any\?>\)""")
        private val VALIDATE = Regex("""\bfun validateCreate\(""")
        private val NEW_ROW = Regex("""private fun newRow\(body: Map<String, Any\?>\)""")

        // Fields.text(body, "title", ...) or body["title"]: what a create request reads.
        private val READ = Regex("""(?:\(\s*body,\s*|\bbody\[)"(\w+)"""")
        private val SECRET = Regex("""\bproperty = "(\w+)",""")
        private val FIND_BY_KEY = Regex("""\bfun findByKey\(([^)]*)\)""")
        private val PARAMETER = Regex("""(\w+): (\w+)""")
        private val REQUIRED_CHECK = Regex("""\bstore\.exists([A-Z]\w*)\(\w+\.(\w+)\)""")
        private val OPTIONAL_CHECK = Regex("""\b\w+\.(\w+)\?\.let \{ if \(!store\.exists([A-Z]\w*)\(it\)\)""")

        // What the store's search reads is the text that names a row.
        private val NAME_SEARCH = Regex("""lower\(r\.(\w+)\) like :search""")

        private val CHOOSES_DEPARTMENT = Regex("""\bRecordOwnership\.chooseDepartment\(""")
        private val WRITE_ALL = Regex("""\bconst val WRITE_ALL = "([^"$]+)"""")

        // The list's one filter without a type is the text that names a row.
        private val NAME_FILTER = Regex("""ListFilter\("(\w+)"\)""")

        /** `departmentId` as words for a comment. */
        fun words(name: String): String = EntityNames.words(name.replaceFirstChar { it.uppercase(Locale.ROOT) }).joinToString(" ")
    }
}
