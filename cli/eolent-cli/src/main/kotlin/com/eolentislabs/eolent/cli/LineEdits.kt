package com.eolentislabs.eolent.cli

/**
 * The edits `--lines-of` makes to the files of the record. Each replaces a text that `entity add` wrote; a file that does
 * not have it (changed by hand) throws [IllegalStateException] with what to do, before anything is written.
 */
@Suppress("TooManyFunctions")
internal class LineEdits(
    private val parent: String,
    private val plural: String,
    private val variable: String,
    /** The property of the record that holds the computed sum, or null. */
    private val total: String?,
    private val words: String,
) {
    private val plurals = plural.replaceFirstChar { it.lowercase() }
    private val lines = "${variable}Lines"

    private fun stop(file: String): Nothing =
        throw IllegalStateException(
            "$file is not as eolent entity add writes it: write the lines by hand (as hub spec/lines.md says), or undo the change " +
                "and run the command again",
        )

    private fun String.once(
        old: String,
        new: String,
        file: String,
    ): String {
        val at = indexOf(old)
        if (at < 0 || indexOf(old, at + old.length) >= 0) stop(file)
        return substring(0, at) + new + substring(at + old.length)
    }

    private fun String.every(
        old: String,
        new: String,
        file: String,
    ): String {
        if (old !in this) stop(file)
        return replace(old, new)
    }

    fun domain(text: String): String =
        if (total == null) {
            text
        } else {
            text
                .once(
                    "\n) {\n",
                    "\n    /** Computed by the server from the lines when they are saved ([${parent}Totals]). */\n" +
                        "    val $total: BigDecimal = BigDecimal.ZERO,\n) {\n",
                    "$parent.kt",
                ).withImport("java.math.BigDecimal")
        }

    fun row(text: String): String {
        val file = "Jpa${parent}Store.kt"
        val base = Regex("""\) : (TenantScopedEntity|PersonOwnedEntity|DepartmentOwnedEntity)\(\)""").find(text)?.value ?: stop(file)
        var result = text.once(base, "$base,\n    RecordWithLines", file)
        val column =
            total
                ?.let {
                    "    @field:Column(name = \"${column(it)}\", nullable = false, precision = 19, scale = 4)\n" +
                        "    open var $it: BigDecimal = BigDecimal.ZERO\n\n"
                }.orEmpty()
        val marker = "    // Open, like every member of an entity, so Hibernate can make lazy proxies of it.\n"
        result =
            result.once(
                marker,
                column +
                    "    // A change of its lines is a change of the $words: a new version, the one its ETag is made of.\n" +
                    "    override fun linesChanged() {\n        etag = UUID.randomUUID().toString()\n    }\n\n" +
                    marker,
                file,
            )
        if (total != null) {
            val mapped = Regex("""open fun to$parent\(\): $parent = $parent\(.*\)\n""").find(result)?.value ?: stop(file)
            result = result.once(mapped, mapped.removeSuffix(")\n") + ", $total = $total)\n", file)
            result = result.withImport("java.math.BigDecimal")
        }
        return result.withImport("com.eolentislabs.eolent.kernel.lines.RecordWithLines")
    }

    fun useCases(text: String): String {
        val file = "$plural.kt"
        var result =
            text.once(
                "    fun create(body: Map<String, Any?>): $parent {\n",
                "    /** [save] adds what is saved with the new $words, in its unit of work, and answers it as stored. */\n" +
                    "    fun create(\n        body: Map<String, Any?>,\n" +
                    "        save: ($parent, Outbox) -> $parent = { created, _ -> created },\n    ): $parent {\n",
                file,
            )
        result =
            result.every(
                "unitOfWork.run { outbox -> add(created, outbox) }",
                "unitOfWork.run { outbox -> add(created, outbox, save) }",
                file,
            )
        result = auditShown(removal(adding(updating(result, file), file), file), file)
        return problems(result, file)
    }

    private fun updating(
        text: String,
        file: String,
    ): String {
        var result = text
        // Before ifMatch, which stays last: the calls that give it as a trailing lambda keep working.
        val hooks =
            "        checked: ($parent) -> Unit = {},\n        save: ($parent, Outbox) -> $parent = { after, _ -> after },\n" +
                "        ifMatch: ($parent) -> Unit,\n"
        val keyed = "keyed { change(id, patch, ifMatch) }"
        val update = Regex("""        ifMatch: \($parent\) -> Unit,\n(?=\n*    \): $parent =)""")
        if (!update.containsMatchIn(result)) stop(file)
        result = update.replace(result) { hooks }
        if (keyed in result) result = result.replace(keyed, "keyed { change(id, patch, checked, save, ifMatch) }")
        result =
            result.once(
                "            ifMatch(before)\n            val after =\n",
                "            ifMatch(before)\n            checked(before)\n            val after =\n",
                file,
            )
        result =
            result.once(
                "            store.update(after)\n" +
                    "            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.UPDATE, after.id.toString(), " +
                    "AuditChanges.between(shown(before), shown(after)))\n            after\n",
                "            store.update(after)\n            val stored = save(after, outbox)\n" +
                    "            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.UPDATE, after.id.toString(), " +
                    "AuditChanges.between(shown(before), shown(stored)))\n            stored\n",
                file,
            )
        return result
    }

    private fun adding(
        text: String,
        file: String,
    ): String {
        var result = text
        result =
            result.once(
                "    private fun add(\n        created: $parent,\n        outbox: Outbox,\n    ): $parent {\n",
                "    private fun add(\n        created: $parent,\n        outbox: Outbox,\n" +
                    "        save: ($parent, Outbox) -> $parent = { row, _ -> row },\n    ): $parent {\n",
                file,
            )
        result =
            result.once(
                "        store.add(created)\n        audit.recordChange(outbox, MODULE, ENTITY, AuditKind.CREATE, created.id.toString(), " +
                    "AuditChanges.between(null, shown(created)))\n        return created\n",
                "        store.add(created)\n        val stored = save(created, outbox)\n" +
                    "        audit.recordChange(outbox, MODULE, ENTITY, AuditKind.CREATE, created.id.toString(), " +
                    "AuditChanges.between(null, shown(stored)))\n        return stored\n",
                file,
            )
        return result
    }

    private fun removal(
        text: String,
        file: String,
    ): String {
        var result = text
        val delete = "    fun delete(\n        id: String,\n        ifMatch: ($parent) -> Unit,\n"
        if (delete in result) {
            result =
                result
                    .once(
                        delete,
                        "    fun delete(\n        id: String,\n        removed: ($parent, Outbox) -> Unit = { _, _ -> },\n" +
                            "        ifMatch: ($parent) -> Unit,\n",
                        file,
                    ).once(
                        "            store.remove(before.id)\n",
                        "            removed(before, outbox)\n            store.remove(before.id)\n",
                        file,
                    )
        }
        return result
    }

    private fun auditShown(
        text: String,
        file: String,
    ): String {
        if (total == null) return text
        val created = Regex("""\n            \.put\("createdAt", (\w+)\.createdAt\.toString\(\)\)""").find(text) ?: stop(file)
        val row = created.groupValues[1]
        return text.replaceRange(created.range, "\n            .put(\"$total\", $row.$total)" + created.value)
    }

    // Every wrong value of a body, read by the reads of a create and of a change that the file has: a request with lines
    // names all that is wrong with the record and with its lines in one answer.
    private fun problems(
        text: String,
        file: String,
    ): String {
        val newRow = text.substringAfter("    private fun newRow(", "").substringBefore("version = newVersion(),")
        val creates =
            Regex("""^ +(\w+) = (.+),$""", RegexOption.MULTILINE)
                .findAll(newRow)
                .map { it.groupValues[2] }
                .filter { readable(it) }
                .toList()
        val patched = text.substringAfter("before.copy(\n", "").substringBefore("version = newVersion(),")
        val changes =
            Regex("""^ +(\w+) = if \("\1" in patch\) (.+) else before\.\1,$""", RegexOption.MULTILINE)
                .findAll(patched)
                .map { it.groupValues[1] to it.groupValues[2] }
                .filter { readable(it.second) }
                .toList()
        val functions =
            buildString {
                append("    /** Every value of a create body that cannot be read, into [errors]. */\n")
                append("    fun createProblems(\n        body: Map<String, Any?>,\n        errors: MutableList<ValidationItem>,\n    ) {\n")
                creates.forEach { append("        collect(errors) { $it }\n") }
                append("    }\n\n")
                append("    /** The same of a change of [before]: of the values the change names. */\n")
                append("    fun patchProblems(\n        before: $parent,\n        patch: Map<String, Any?>,\n")
                append("        errors: MutableList<ValidationItem>,\n    ) {\n")
                changes.forEach { (name, read) -> append("        if (\"$name\" in patch) collect(errors) { $read }\n") }
                append("    }\n\n")
                append("    private fun collect(\n        errors: MutableList<ValidationItem>,\n        read: () -> Any?,\n    ) {\n")
                append("        try {\n            read().let {}\n        } catch (refused: ValidationException) {\n")
                append("            errors += refused.items\n        }\n    }\n\n")
            }
        return text
            .once("    private fun newRow(", functions + "    private fun newRow(", file)
            .withImport("com.eolentislabs.eolent.kernel.errors.ValidationException")
            .withImport("com.eolentislabs.eolent.kernel.errors.ValidationItem")
    }

    // A read of the body that can be repeated: not one of a secret, which needs the row's id and protects what it reads.
    private fun readable(expression: String): Boolean =
        Regex("""\b(body|patch)\b""").containsMatchIn(expression) && "secrets." !in expression

    fun controller(text: String): String {
        val file = "${plural}Controller.kt"
        var result =
            text.once(
                "    private val cursors: ListCursors,\n",
                "    private val cursors: ListCursors,\n    private val $lines: ${parent}Lines,\n    private val lineLimit: LineLimit,\n",
                file,
            )
        val answer = Regex("""return created(\.response\(\))?\n""").find(result)?.groupValues?.get(1) ?: stop(file)
        if ("    fun create(\n" in result) {
            result =
                result.once(
                    "        val created = $plurals.create(body)\n",
                    "        val errors = mutableListOf<ValidationItem>()\n" +
                        "        val sent = RecordLineRequests.read(body, lineLimit, nullIsNone = true, errors)\n" +
                        "        val (created, saved) = $lines.create(body, sent, errors)\n",
                    file,
                )
            result = result.once("return created$answer\n", "return created$answer.document(saved)\n", file)
        }
        result = result.once("return found$answer\n", "return found$answer.document($lines.of(found.id))\n", file)
        val update =
            Regex(
                """        val changed = $plurals\.update\((\w+), patch\) """ +
                    """\{ current -> Versions\.requireIfMatch\(request, current\.version\) }\n""",
            ).find(result) ?: stop(file)
        val id = update.groupValues[1]
        result =
            result.once(
                update.value,
                "        val errors = mutableListOf<ValidationItem>()\n" +
                    "        val sent = RecordLineRequests.read(patch, lineLimit, nullIsNone = false, errors)\n" +
                    "        val (changed, saved) =\n" +
                    "            $lines.update($id, patch, sent, errors) " +
                    "{ current -> Versions.requireIfMatch(request, current.version) }\n",
                file,
            )
        result = result.once("return changed$answer\n", "return changed$answer.document(saved)\n", file)
        if ("$plurals.delete(" in result) result = result.once("$plurals.delete(", "$lines.delete(", file)
        if ("return restored$answer\n" in result) {
            result = result.once("return restored$answer\n", "return restored$answer.document($lines.of(restored.id))\n", file)
        }
        result = result.every("    ): $parent {\n", "    ): ${parent}Document {\n", file)
        if (total != null) result = totalInAnswers(result, file)
        return result
            .withImport("com.eolentislabs.eolent.kernel.errors.ValidationItem")
            .withImport("com.eolentislabs.eolent.kernel.lines.LineLimit")
            .withImport("com.eolentislabs.eolent.web.api.RecordLineRequests")
            .withImport("$PACKAGE_MARK.application.${parent}Lines")
    }

    /**
     * The controller of an action of the record that was added before the lines: it answers with them, as the read does.
     * Null when [text] is not such a controller.
     */
    fun actionController(
        text: String,
        path: String,
    ): String? {
        val route = "@PostMapping(\"/api/v1/$path/{${variable}Id}/actions/"
        val answer = Regex("""        return answer(\.response\(\))?\n""").find(text)
        if (route !in text || "    ): $parent {\n" !in text || answer == null) return null
        val file = "the controller of an action of $parent"
        return text
            .once(
                "    private val action: ",
                "    private val $lines: ${parent}Lines,\n    private val action: ",
                file,
            ).once("    ): $parent {\n", "    ): ${parent}Document {\n", file)
            .once(answer.value, answer.value.removeSuffix("\n") + ".document($lines.of(answer.id))\n", file)
            .withImport("$PACKAGE_MARK.application.${parent}Lines")
    }

    // The API's own answer classes (of an entity with secrets, and of the items of one with long text) get the sum too.
    private fun totalInAnswers(
        text: String,
        file: String,
    ): String {
        var result = text
        if ("data class $parent(\n" in result) {
            val start = result.indexOf("data class $parent(\n")
            val end = result.indexOf("\n)\n", start)
            if (end < 0) stop(file)
            result = result.substring(0, end) + "\n    val $total: BigDecimal," + result.substring(end)
            val mapped = Regex("""private fun ${parent}Record\.response\(\) = $parent\(.*\)\n""").find(result)?.value ?: stop(file)
            result = result.once(mapped, mapped.removeSuffix(")\n") + ", $total = $total)\n", file).withImport("java.math.BigDecimal")
        }
        if ("data class ${parent}ListItem(" in result) {
            result =
                result
                    .once("    val updatedAt: Instant,\n", "    val updatedAt: Instant,\n    val $total: BigDecimal,\n", file)
                    .once("        updatedAt = updatedAt,\n", "        updatedAt = updatedAt,\n        $total = $total,\n", file)
                    .withImport("java.math.BigDecimal")
        }
        return result
    }

    companion object {
        /** Stands for the module's package in an import of an edit; [LinesAdd] puts it in. */
        const val PACKAGE_MARK = "eolent.module.package"

        fun column(property: String): String = EntityNames.words(property.replaceFirstChar { it.uppercase() }).joinToString("_")

        /** [this] with the import of [name], at its place among the imports; unchanged when it has it. */
        fun String.withImport(name: String): String {
            if (Regex("(?m)^import ${Regex.escape(name)}$").containsMatchIn(this)) return this
            val all = split('\n').toMutableList()
            val imports = all.indices.filter { all[it].startsWith("import ") }
            val after = imports.firstOrNull { all[it].removePrefix("import ") > name } ?: (imports.lastOrNull()?.plus(1) ?: 1)
            all.add(after, "import $name")
            return all.joinToString("\n")
        }
    }
}
