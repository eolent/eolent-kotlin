package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.ApiNames
import com.eolentislabs.eolent.cli.EntityDefinitions
import com.eolentislabs.eolent.cli.EntityNames
import com.eolentislabs.eolent.cli.Manifests
import com.eolentislabs.eolent.cli.ModuleNames
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files

/** The manifest, the screen definitions and the guide of an imported module. */
internal class ImportDescriptions(
    private val module: GenModule,
    private val names: ModuleNames,
    private val others: Map<String, ModuleNames>,
) {
    private val mapper = JsonMapper.builder().build()

    fun manifest(): ByteArray {
        val manifest = Manifests.empty(names)
        manifest.put(
            "description",
            "Read-only screens over tables of the schema ${module.report.schema} that another application owns. " +
                ImportGenerator.NOTICE,
        )
        if (module.otherModules.isNotEmpty()) {
            val dependencies = manifest.putArray("dependencies")
            module.otherModules.forEach { dependencies.addObject().put("name", others.getValue(it).kebab) }
        }
        val permissions = manifest.withArray("permissions")
        val entities = manifest.withArray("entities")
        val operations = manifest.withArray("operations")
        for (entity in module.entities) {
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
            listOf(
                Triple("List", path, "The ${entity.plural}."),
                Triple("Get", "$path/{${ApiNames.variable(entity.name)}Id}", "One ${entity.name}."),
            ).forEach { (suffix, at, about) ->
                operations
                    .addObject()
                    .put("operationId", "$prefix$suffix")
                    .put("method", "GET")
                    .put("path", at)
                    .put("description", "$about ${ImportGenerator.NOTICE}")
                    .put("permission", "$group.Read")
                    .put("entity", entity.name)
            }
        }
        return Manifests.text(manifest)
    }

    /** The definition of an entity's screens, read-only. */
    fun definition(entity: GenEntity): ByteArray {
        val node = mapper.createObjectNode()
        node
            .put("definitionVersion", EntityDefinitions.VERSION)
            .put("module", names.pascal)
            .put("entity", entity.name)
            .put("plural", entity.plural)
            .put("apiPath", ApiNames.apiPath(entity.plural))
            .put("idParam", ApiNames.variable(entity.name) + "Id")
            .put("operationPrefix", EntityNames.camel(names.kebab) + entity.plural)
        // Without a text field that names a row, the screens show its identifier.
        if (entity.properties.none { it.type == "String" && it.column.source.codes == null }) node.put("display", "id")
        val fields = node.putArray("fields")
        for (property in entity.properties) {
            val source = property.column.source
            val field =
                fields
                    .addObject()
                    .put("name", property.name)
                    .put("type", type(property))
                    .put("required", !property.nullable)
            val length = source.length
            if (length != null && source.use != "reference" && source.codes == null) field.put("length", length)
            entity.references.firstOrNull { it.property == property }?.let { field.put("reference", it.entity) }
            val values = source.codes?.mapNotNull { it.name }.orEmpty()
            if (values.isNotEmpty()) values.forEach(field.putArray("values")::add)
        }
        node
            .put("create", false)
            .put("update", false)
            .put("delete", false)
            .put("deletePermission", "Delete")
        val references = node.putObject("references")
        entity.references.forEach { references.set(it.property.name, target(it)) }
        return EntityDefinitions.text(node)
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
        val other = reference.module
        if (other == null) {
            val entity = module.entities.first { it.name == reference.entity }
            plural = entity.plural
            display = entity.display?.name ?: "id"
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
        }
        return mapper
            .createObjectNode()
            .put("entity", reference.entity)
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
        |- Every entity is read-only. **${ImportGenerator.NOTICE}** Say so on the screens you build over it.
        |- The tables are not in the migrations. The scripts in `import/` added what Eolent needs; run `adopt` before the application, and `rollback` to remove it.
        |- The records belong to one tenant: set `eolent.bound-tenants.${names.kebab}` to its id (a single deployment needs no setting). Without it the host does not start.
        |- The key of a table never leaves the server: the API names a row by `eolent_id` (or by its UUID key).
        |- A column that looks like a secret, and one of a type that is not supported, is not in the module.
        |- A reference that no foreign key enforces is optional: a row that names a record that is gone is shown without it.
        |- `auditing` in `module.json` is for what the API writes, and this module writes nothing, so the history of its records stays empty.
        |${if (module.zoned) "- Times without a zone are read in `${names.kebab}.time-zone` (an IANA name, UTC by default).\n" else ""}
        """.trimMargin().trimEnd() + "\n"
}
