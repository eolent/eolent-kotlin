package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.ApiNames
import com.eolentislabs.eolent.cli.EntityDefinitions
import com.eolentislabs.eolent.cli.EntityNames
import com.eolentislabs.eolent.cli.FilePlan
import com.eolentislabs.eolent.cli.Manifests
import com.eolentislabs.eolent.cli.ModuleNames
import com.eolentislabs.eolent.cli.ValueMessages
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files

/** The manifest, the screen definitions and the guide of an imported module. */
@Suppress("TooManyFunctions") // One writer of what a module declares.
internal class ImportDescriptions(
    private val module: GenModule,
    private val names: ModuleNames,
    private val others: Map<String, ModuleNames>,
) {
    private val mapper = JsonMapper.builder().build()

    fun manifest(plan: FilePlan): ByteArray {
        val manifest = Manifests.empty(names)
        manifest.put(
            "description",
            "${if (writes) "Screens" else "Read-only screens"} over tables of the schema ${module.report.schema} that " +
                "another application owns. " +
                ImportGenerator.NOTICE,
        )
        if (module.otherModules.isNotEmpty()) {
            val dependencies = manifest.putArray("dependencies")
            module.otherModules.forEach { dependencies.addObject().put("name", others.getValue(it).kebab) }
        }
        val permissions = manifest.withArray("permissions")
        val entities = manifest.withArray("entities")
        val operations = manifest.withArray("operations")
        module.entities.forEach { declare(it, permissions, entities, operations) }
        duplicates(plan, manifest)
        return Manifests.text(manifest)
    }

    // The permissions, the entity and the operations of one entity.
    private fun declare(
        entity: GenEntity,
        permissions: ArrayNode,
        entities: ArrayNode,
        operations: ArrayNode,
    ) {
        val group = "${names.pascal}.${entity.plural}"
        permissions.addObject().put("name", group).put("displayName", entity.plural)
        permissions
            .addObject()
            .put("name", "$group.Read")
            .put("displayName", "Read ${entity.plural}")
            .put("parent", group)
        entities
            .addObject()
            .put("name", entity.name)
            .put("tenancy", "boundTenant")
            .put("auditing", true)
        val prefix = EntityNames.camel(names.kebab) + entity.plural
        val path = "/api/v1/${ApiNames.apiPath(entity.plural)}"
        val one = "$path/{${ApiNames.variable(entity.name)}Id}"
        val served =
            mutableListOf(
                Served("List", "GET", path, "The ${entity.plural}.", "Read"),
                Served("Get", "GET", one, "One ${entity.name}.", "Read"),
            )
        if (entity.writable) {
            listOf("Create" to "Create ${entity.plural}", "Update" to "Change ${entity.plural}").forEach { (action, shown) ->
                permissions
                    .addObject()
                    .put("name", "$group.$action")
                    .put("displayName", shown)
                    .put("parent", group)
            }
            served += Served("Create", "POST", path, "Create a ${entity.name}.", "Create")
            served += Served("Update", "PATCH", one, "Change a ${entity.name} (JSON Merge Patch).", "Update")
        }
        if (entity.deletable) {
            permissions
                .addObject()
                .put("name", "$group.Delete")
                .put("displayName", "Delete ${entity.plural}")
                .put("parent", group)
            served += Served("Delete", "DELETE", one, "Delete a ${entity.name}.", "Delete")
        }
        served.forEach {
            operations
                .addObject()
                .put("operationId", "$prefix${it.suffix}")
                .put("method", it.method)
                .put("path", it.path)
                .put("description", "${it.about} ${ImportGenerator.NOTICE}")
                .put("permission", "$group.${it.action}")
                .put("entity", entity.name)
        }
    }

    private class Served(
        val suffix: String,
        val method: String,
        val path: String,
        val about: String,
        val action: String,
    )

    // The 409 of a unique index of the database, one code for each written entity, with its texts.
    private fun duplicates(
        plan: FilePlan,
        manifest: ObjectNode,
    ) {
        val texts = mutableMapOf<String, MutableMap<String, String>>()
        for (entity in module.entities.filter { it.writable }) {
            val code = "${module.name}.${entity.name}.Duplicate"
            Manifests.addError(manifest, code, "A unique index of the database already holds one of the values of the ${entity.name}.")
            texts.getOrPut("en", ::mutableMapOf)["$code.Title"] =
                "Another record has one of these values, and it must be unique; nothing was written"
            texts.getOrPut("cs", ::mutableMapOf)["$code.Title"] =
                "Jiný záznam má některou z těchto hodnot a ta musí být jedinečná; nic nebylo zapsáno"
        }
        for (entity in module.entities.filter { ImportWriteGenerator(module, names, others, it).keepsRoot }) {
            val code = "${module.name}.${entity.name}.PartOfAnother"
            Manifests.addError(manifest, code, "The ${entity.name} is also a record of another entity of the module, so it is not deleted.")
            texts.getOrPut("en", ::mutableMapOf)["$code.Title"] =
                "This record is also a record of another kind, which deleting it would take along; nothing was written"
            texts.getOrPut("cs", ::mutableMapOf)["$code.Title"] =
                "Tento záznam je i záznamem jiného druhu a ten by smazání odstranilo také; nic nebylo zapsáno"
        }
        ValueMessages.add(plan, manifest, names, "", emptyList(), texts)
    }

    /** The definition of an entity's screens, read-only. */
    fun definition(entity: GenEntity): ByteArray {
        val node = mapper.createObjectNode()
        node
            .put("definitionVersion", EntityDefinitions.VERSION)
            .put("module", names.pascal)
            .put("entity", entity.name)
            .put("plural", entity.plural)
        putLabels(node, entity)
        // After the labels, in the order of the keys that eolent-dotnet writes.
        node
            .put("apiPath", ApiNames.apiPath(entity.plural))
            .put("idParam", ApiNames.variable(entity.name) + "Id")
            .put("operationPrefix", EntityNames.camel(names.kebab) + entity.plural)
        // What the report says names a row: the screens would otherwise pick a text field of their own, also one that may be empty.
        node.put("display", entity.display?.name ?: "id")
        // The columns of the list after the one that names the record.
        entity.columns.forEach(node.putArray("columns")::add)
        val fields = node.putArray("fields")
        for (property in entity.properties) {
            val source = property.column.source
            val field =
                fields
                    .addObject()
                    .put("name", property.name)
            fieldLabel(property)?.let { field.put("label", it) }
            field
                .put("type", type(property))
                .put("required", required(entity, property))
            val length = source.length
            if (length != null && source.use != "reference" && source.codes == null) field.put("length", length)
            putNumberFormat(field, property)
            entity.references.firstOrNull { it.property == property }?.let { field.put("reference", it.entity) }
            val values = source.codes?.mapNotNull { it.name }.orEmpty()
            if (values.isNotEmpty()) values.forEach(field.putArray("values")::add)
            if (entity.writable && source.use !in setOf("field", "reference")) field.put("readOnly", true)
        }
        node
            .put("create", entity.writable)
            .put("update", entity.writable)
            // Another application writes the tables too (hub spec/api-conventions.md section 8).
            .put("externalChanges", true)
        // The screens put a section of these records under a record they refer to, which filters the list by that reference.
        if (!hasSections(module, entity)) node.put("listFilters", false)
        // The sections of the entities that refer to one of these are put under this record too.
        val same = sameRecordAs(entity)
        if (same.isNotEmpty()) same.forEach(node.putArray("sameRecordAs")::add)
        putWhatIsAbsent(node, module, entity)
        node
            .put("delete", entity.deletable)
            .put("deletePermission", "Delete")
        val references = node.putObject("references")
        entity.references.forEach { references.set(it.property.name, target(it)) }
        // The list takes q together with its filters and sorts: its screen has a search box, and a picker reads its pages.
        node.put("search", true)
        return EntityDefinitions.text(node)
    }

    // What the screens call the entity, as the report says.
    private fun putLabels(
        node: ObjectNode,
        entity: GenEntity,
    ) {
        val labels = module.report.labels ?: return
        val said = labels.entities[entity.name]
        node
            .put("label", said?.one ?: ImportLabels.words(entity.name) ?: entity.name)
            .put("pluralLabel", said?.many ?: ImportLabels.words(entity.plural) ?: entity.plural)
    }

    private fun fieldLabel(property: GenProperty): String? =
        module.report.labels
            ?.fields
            ?.get(ImportLabels.key(property.part.table.source.table, property.column.source.column))

    // The referred entities whose records include these under the same id: the same first table, and no table that these may
    // lack. A sales order is the sale it is, so the lines of the sale are its lines.
    private fun sameRecordAs(entity: GenEntity): List<String> {
        val own =
            entity.parts
                .filterNot { it.optional }
                .map { it.table }
                .toSet()
        val referred =
            module.entities
                .flatMap { it.references }
                .filter { it.module == null }
                .map { it.entity }
                .toSet()
        return module.entities
            .filter { other ->
                other != entity && other.name in referred && other.root == entity.root &&
                    other.parts.filterNot { it.optional }.all { it.table in own }
            }.map { it.name }
    }

    // What a form asks for: of a written entity, what a create cannot do without.
    private fun required(
        entity: GenEntity,
        property: GenProperty,
    ): Boolean {
        if (!entity.writable) return !property.nullable
        val column = property.column
        val asked = column.source.required?.answer == "request"
        return !property.part.optional && column.source.use in setOf("field", "reference") &&
            (asked || (!column.nullable && !column.defaulted))
    }

    private val writes: Boolean get() = module.entities.any { it.writable }

    private fun written(): String {
        val entities = module.entities.filter { it.writable }.joinToString { it.name }
        val rest = module.entities.filterNot { it.writable }.joinToString { it.name }
        val readOnly = if (rest.isEmpty()) "" else " Read-only: $rest."
        val removed = module.entities.filter { it.deletable }.joinToString { it.name }
        val deleted = if (removed.isEmpty()) "Nothing is deleted." else "Deleted: $removed."
        return "- Created and changed through the API: $entities.$readOnly $deleted " +
            "**${ImportGenerator.NOTICE}** Say so on the screens you build over it.\n" +
            "- A change locks the rows of the record, then compares the version: the other application does not do so, and " +
            "what it saves from a form it opened earlier overwrites the change.\n" +
            "- A rule of the database that the module does not know answers `409 Eolent.RefusedByDatabase`, a unique index " +
            "`409 ${module.name}.<Entity>.Duplicate`; either way nothing is written."
    }

    private fun type(property: GenProperty): String =
        when (property.type) {
            "String" -> "string"
            "Int" -> "int"
            "Long" -> "long"
            "BigDecimal" -> "decimal"
            "Boolean" -> "bool"
            "LocalDate" -> "date"
            "Instant" -> "datetime"
            else -> "guid"
        }

    private fun target(reference: GenReference): ObjectNode {
        var plural = Naming.plural(reference.entity)
        var path: String? = null
        var display: String? = null
        var label: String? = null
        val other = reference.module
        if (other == null) {
            val entity = module.entities.first { it.name == reference.entity }
            plural = entity.plural
            display = entity.display?.name ?: "id"
            label =
                module.report.labels?.let {
                    it.entities[entity.name]?.one ?: ImportLabels.words(entity.name) ?: entity.name
                }
        } else {
            val file =
                others
                    .getValue(other)
                    .app.root
                    .resolve(EntityDefinitions.path(others.getValue(other), reference.entity))
            val described: JsonNode? = if (Files.isRegularFile(file)) mapper.readTree(Files.readString(file)) else null
            described?.get("plural")?.asString()?.let { plural = it }
            path = described?.get("apiPath")?.asString()
            display = described?.let(::displayOf)
            label = described?.get("label")?.asString()
        }
        val node = mapper.createObjectNode()
        other?.let { node.put("module", it) }
        node.put("entity", reference.entity)
        label?.let { node.put("label", it) }
        return node
            .put("apiPath", path ?: ApiNames.apiPath(plural))
            .put("idParam", ApiNames.variable(reference.entity) + "Id")
            .put("display", display ?: "name")
            .put("plural", plural)
    }

    private fun displayOf(definition: JsonNode): String =
        definition["display"]?.asString()
            ?: definition["fields"]
                ?.firstOrNull { it["type"].asString() == "string" && it["values"] == null }
                ?.get("name")
                ?.asString()
            ?: "id"

    /** What the module's guide says below the line that asks its author to describe it. */
    fun guide(): String =
        """
        |
        |## Made from another application's tables
        |
        |Screens over the ${if (module.report.database == DbKind.MYSQL.provider) "database" else "schema"} `${module.report.schema}` that another application owns and keeps writing. Generated by `eolent db import` from `import/${module.name}.import.json`; the code is yours.
        |
        |${if (writes) written() else "- Every entity is read-only. **${ImportGenerator.NOTICE}** Say so on the screens you build over it."}
        |- The tables are not in the migrations. The scripts in `import/` added what Eolent needs; run `adopt` before the application, and `rollback` to remove it.
        |- The records belong to one tenant: set `eolent.bound-tenants.${names.kebab}` to its id (a single deployment needs no setting). Without it the host does not start.
        |- The key of a table never leaves the server: the API names a row by `eolent_id` (or by its UUID key).
        |- A column that looks like a secret, and one of a type that is not supported, is not in the module.
        |- A reference that no foreign key enforces is optional: a row that names a record that is gone is shown without it.
        |- `auditing` in `module.json` is for what the API writes${if (writes) "." else ", and this module writes nothing, so the history of its records stays empty."}
        |${if (module.zoned) "- Times without a zone are read in `${names.kebab}.time-zone` (an IANA name, UTC by default).\n" else ""}
        """.trimMargin().trimEnd() + "\n"
}

private fun filtersByReferences(entity: GenEntity) = entity.references.all { reference -> entity.filters.any { it.reference == reference } }

// No time of creation where the table has no such column, and no menu entry for a shared table that is reached through
// the entities over its parts: every one of its rows is in one of them.
private fun putWhatIsAbsent(
    node: ObjectNode,
    module: GenModule,
    entity: GenEntity,
) {
    if (entity.created == null) node.put("createdAt", false)
    if (reachedThroughParts(module, entity)) node.put("menu", false)
}

// The places of an amount, and no grouping for the key that people use as a number (`key.shown`).
private fun putNumberFormat(
    field: ObjectNode,
    property: GenProperty,
) {
    val source = property.column.source
    if (property.type == "BigDecimal" && source.precision != null) field.put("scale", source.scale ?: 0)
    if (property.column.number) field.put("grouping", false)
}

// Every row of the entity over the root alone is also a record of an entity over one of its parts, and each part has an
// entity of just that part: the people under customers and suppliers need no place in the menu of their own.
private fun reachedThroughParts(
    module: GenModule,
    entity: GenEntity,
): Boolean {
    val root = entity.source.root
    if (!entity.source.rootOnly || module.report.table(root)?.rowsWithoutPart != 0L) return false
    val over = module.entities.filter { it.source.root == root && !it.source.rootOnly }
    val parts = over.flatMap { it.source.requiredParts.take(1) + it.source.optionalParts.map { part -> part.table } }.distinct()
    return parts.isNotEmpty() && parts.all { part -> over.any { it.source.requiredParts == listOf(part) } }
}

// Whether the screens put a section of the entity under the records it refers to. Every row of an entity over the root alone
// is also a record of an entity over one of its parts, whose section shows it: a second section would list the same records
// again. It is left out only when each part of the root has an entity of just that part with such a section, and no row is
// without a part: otherwise some rows would be in no section.
private fun hasSections(
    module: GenModule,
    entity: GenEntity,
): Boolean {
    if (!filtersByReferences(entity)) return false
    val root = entity.source.root
    if (!entity.source.rootOnly || entity.references.isEmpty() || module.report.table(root)?.rowsWithoutPart != 0L) return true
    val own = entity.references.map { it.property.column.source.column }
    val over = module.entities.filter { it.source.root == root && !it.source.rootOnly }
    val parts = over.flatMap { it.source.requiredParts.take(1) + it.source.optionalParts.map { part -> part.table } }.distinct()
    val shown =
        parts.isNotEmpty() &&
            parts.all { part ->
                over.any { other ->
                    other.source.requiredParts == listOf(part) && filtersByReferences(other) &&
                        other.references.map { it.property.column.source.column }.containsAll(own)
                }
            }
    return !shown
}
