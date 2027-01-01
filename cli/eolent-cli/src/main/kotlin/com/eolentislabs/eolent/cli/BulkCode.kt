package com.eolentislabs.eolent.cli

/** The code of the controller of the operations over many records, and the values its template and its test take. */
internal object BulkCode {
    fun values(
        module: ModuleNames,
        shape: BulkShape,
    ): Map<String, String> {
        val entity = shape.entity
        val action = if (shape.deletePermission != null) "delete-many" else "change-many"
        return mapOf(
            "Entity" to entity,
            "Plural" to shape.plural,
            "plural" to variableOf(shape.plural),
            "entityWords" to EntityNames.words(entity).joinToString(" "),
            "pluralWords" to EntityNames.words(shape.plural).joinToString(" "),
            "path" to shape.route.path,
            // Template blocks do not nest, and these are inside the test's block of a delete.
            "RestoreTitle" to if (shape.restorePermission != null) " and another restores it" else "",
            "RestoreCheck" to
                if (shape.restorePermission != null) {
                    """
                    |
                    |            assertEquals(1, answer("restore-many", mapOf("items" to deleted["items"]))["changed"])
                    """.trimMargin()
                } else {
                    ""
                },
            "BulkImports" to imports(module, shape),
            "BulkOperations" to operations(shape),
            "BulkAction" to action,
            // A stale version is refused before any value is looked at, so the test may clear a property.
            "BulkTestSet" to
                if (action == "change-many") ", \"set\" to mapOf(\"${shape.properties.first().name}\" to null)" else "",
        )
    }

    private fun imports(
        module: ModuleNames,
        shape: BulkShape,
    ): String {
        val web = "com.eolentislabs.eolent.web.api"
        val imports =
            sortedSetOf(
                "$web.BulkEndpoints",
                "$web.BulkResponse",
                "$web.EolentBulk",
                "com.eolentislabs.eolent.web.security.EolentOperation",
                "jakarta.servlet.http.HttpServletRequest",
                "org.springframework.web.bind.annotation.PostMapping",
                "org.springframework.web.bind.annotation.RestController",
                "${module.pkg}.application.${shape.plural}",
            )
        if (shape.restorePermission != null) imports += "com.eolentislabs.eolent.kernel.persistence.DeletedRecords"
        if (shape.updatePermission != null) {
            imports += "$web.BulkProperty"
            if (shape.properties.any { it.type != "STRING" }) imports += "$web.BulkType"
        }
        return imports.joinToString("\n") { "import $it" }
    }

    private fun operations(shape: BulkShape): String = listOfNotNull(delete(shape), change(shape), restore(shape)).joinToString("\n")

    private fun delete(shape: BulkShape): String? {
        val permission = shape.deletePermission ?: return null
        val rows = variableOf(shape.plural)
        val answer = if (shape.restorePermission == null) "null" else "deleted.versionOf(MODULE, ENTITY, item.id)"
        return header(shape, "DeleteMany", "delete-many", permission) +
            """
            |    @EolentBulk
            |    fun deleteMany(request: HttpServletRequest): BulkResponse =
            |        bulk.delete(request, MODULE, ENTITY) { item ->
            |            $rows.delete(item.id) { current -> item.requireVersion(current.version) }
            |            $answer
            |        }
            |
            """.trimMargin()
    }

    private fun change(shape: BulkShape): String? {
        val permission = shape.updatePermission ?: return null
        val rows = variableOf(shape.plural)
        val properties =
            shape.properties.joinToString("\n") {
                val type = if (it.type == "STRING") "" else ", BulkType.${it.type}"
                """            BulkProperty("${it.name}"$type),"""
            }
        val method =
            """
            |    fun changeMany(request: HttpServletRequest): BulkResponse =
            |        bulk.change(request, MODULE, ENTITY) { item, set ->
            |            $rows.update(item.id, set) { current -> item.requireVersion(current.version) }.version
            |        }
            |
            """.trimMargin()
        return header(shape, "ChangeMany", "change-many", permission) +
            "    @EolentBulk(\n        set = [\n" + properties + "\n        ],\n    )\n" + method
    }

    private fun restore(shape: BulkShape): String? {
        val permission = shape.restorePermission ?: return null
        val rows = variableOf(shape.plural)
        return header(shape, "RestoreMany", "restore-many", permission) +
            """
            |    @EolentBulk
            |    fun restoreMany(request: HttpServletRequest): BulkResponse =
            |        bulk.restore(request, MODULE, ENTITY) { item ->
            |            deleted.requireVersion(MODULE, ENTITY, item.id, item.version.orEmpty())
            |            $rows.restore(item.id).version
            |        }
            |
            """.trimMargin()
    }

    private fun header(
        shape: BulkShape,
        suffix: String,
        action: String,
        permissionOfOne: String,
    ): String =
        """
        |    @PostMapping("${shape.route.collection}/actions/$action")
        |    @EolentOperation(
        |        "${shape.operationPrefix}$suffix",
        |        idempotent = true,
        |        alsoRequires = ["$permissionOfOne"],
        |    )
        |
        """.trimMargin()
}
