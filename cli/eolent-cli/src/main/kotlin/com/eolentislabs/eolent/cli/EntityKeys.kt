package com.eolentislabs.eolent.cli

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * The natural key of an entity (`--key`, with `--key-within` for a child): the key the other side of a mirror names a row
 * by. The table gets a unique index on (tenant, [parent,] key) and the store `findByKey` and `remove`; an entity with a
 * key and without the native create and update is a mirror that a sync writes through the store.
 */
internal data class EntityKey(
    val field: EntityField,
    val within: EntityField?,
) {
    /** The key's fields in the order the store takes them: the parent's id first. */
    val parts: List<EntityField> = listOfNotNull(within, field)
}

/** `--server`, `--key` and `--key-within`, checked against the fields (hub plan client-of-an-outside-service, decision 1). */
internal object EntityKeys {
    private val KEY_TYPES = setOf(FieldType.STRING, FieldType.INT, FieldType.LONG, FieldType.GUID)

    /** The fields with `--server` applied, the key, and the problem of the first step that failed. */
    data class Read(
        val fields: List<EntityField>,
        val key: EntityKey?,
        val problem: String?,
    )

    /** `--server`, then `--key` and `--key-within`, on the fields `--field` gave (or their problem). */
    fun read(
        parsed: Pair<List<EntityField>, String?>,
        args: Args,
        lookup: Boolean,
    ): Read {
        val (fields, parseProblem) = parsed
        if (parseProblem != null) return Read(fields, null, parseProblem)
        val (marked, serverProblem) = markServer(fields, args.options("server"))
        if (serverProblem != null) return Read(marked, null, serverProblem)
        val (key, keyProblem) = check(marked, args.option("key"), args.option("key-within"), lookup)
        return Read(marked, key, keyProblem)
    }

    private fun find(
        fields: List<EntityField>,
        name: String,
    ): EntityField? = fields.firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** Marks the fields that `--server <field>` names; the problem names one that is not a field. */
    private fun markServer(
        fields: List<EntityField>,
        names: List<String>,
    ): Pair<List<EntityField>, String?> {
        names.firstOrNull { find(fields, it) == null }?.let {
            return emptyList<EntityField>() to
                "--server $it names no field of the entity; give the field with --field too (or the field option server: " +
                "--field $it:string:server)"
        }
        return fields.map { field -> if (names.any { it.equals(field.name, ignoreCase = true) }) field.copy(server = true) else field } to
            null
    }

    // A server field that a client must write (a reference, a lookup's name), and an entity that no client could write.
    private fun serverProblem(
        fields: List<EntityField>,
        lookup: Boolean,
    ): String? {
        fields.firstOrNull { it.server && it.reference != null }?.let {
            return "${it.name} is ref=${it.reference} and server: a reference is checked where a client writes it, and a " +
                "server field is never written by a client; leave out ref= (a plain guid the module fills) or server"
        }
        fields.firstOrNull { it.server && it.addOn != null }?.let {
            return "${it.name} is ref=${it.addOn} and server: a client chooses the add-on's record, and a server field is " +
                "never written by a client; leave out ref= (a plain guid the module fills) or server"
        }
        // The column of --owned is not counted: the web definition has no field for it.
        if (fields.filter { !it.owner }.all { it.server }) {
            return "every field is server, so no create or change could set anything: give at least one field a client writes"
        }
        return "name names a lookup's row and cannot be server: leave out --server name"
            .takeIf { lookup && fields.any { it.name == "name" && it.server } }
    }

    private fun isKey(field: EntityField): Boolean =
        field.type in KEY_TYPES && field.required && field.values.isEmpty() && !field.server && !field.long

    /** The key, or the problem of a command line that cannot work (the rules the tool contract lists). */
    @Suppress("ReturnCount")
    private fun check(
        fields: List<EntityField>,
        key: String?,
        keyWithin: String?,
        lookup: Boolean,
    ): Pair<EntityKey?, String?> {
        serverProblem(fields, lookup)?.let { return null to it }
        if (keyWithin != null && key == null) return null to "--key-within names the parent field the key is unique within: give --key too"
        if (key == null) return null to null
        if (lookup) return null to "a lookup's key is its code (unique in the tenant already): leave out --key"
        val field = find(fields, key) ?: return null to "--key $key names no field of the entity; give the field with --field too"
        if (!isKey(field)) {
            return null to
                "the key ${field.name} must be a required string, int, long or guid field without values= that is not server: " +
                "it names the row on the other side"
        }
        if (field.type == FieldType.STRING && field.length < MIN_KEY_LENGTH) {
            val option = field.name.replaceFirstChar { it.lowercase() } + ":string:required:$MIN_KEY_LENGTH"
            return null to
                "the key ${field.name} is a column of at least $MIN_KEY_LENGTH characters (a shorter code still fits), so the " +
                "generated test can make rows with keys that never collide: --field $option"
        }
        if (field.type == FieldType.STRING && field.length > DISPLAY_INDEX_MAX) {
            return null to "the key ${field.name} is at most $DISPLAY_INDEX_MAX characters long, so that both databases can index it"
        }
        if (keyWithin == null) return EntityKey(field, null) to null
        return within(fields, field, keyWithin)
    }

    // The key within the parent field that --key-within names: a required guid that is not server, not the key itself.
    private fun within(
        fields: List<EntityField>,
        field: EntityField,
        keyWithin: String,
    ): Pair<EntityKey?, String?> {
        val parent =
            find(fields, keyWithin)?.takeIf { it != field }
                ?: return null to
                    "--key-within $keyWithin names no other field of the entity; give the parent's id field (a required guid, " +
                    "usually ref=<Parent>) with --field too"
        if (parent.type != FieldType.GUID || !parent.required || parent.server) {
            return null to
                "the parent field ${parent.name} of --key-within must be a required guid field (usually ref=<Parent>) that is not server"
        }
        return EntityKey(field, parent) to null
    }

    /** What a key means for the code the developer writes next (entity add's next steps). */
    fun next(
        entity: String,
        key: EntityKey?,
        operations: EntityOperations,
    ): List<String> {
        key ?: return emptyList()
        val mirror = !operations.create && !operations.update
        val parent = key.within?.let { "${it.name}, " } ?: ""
        val sync = if (mirror) "; the entity is a mirror: a sync (a job or an action) writes it through the store" else ""
        return listOf("${entity}Store.findByKey($parent${key.field.name}) finds a row by the key the other side names it by$sync")
    }

    /**
     * For a mirror (a key, no native create or update), a line in the generated block of the module's `AGENTS.md`: a sync
     * writes it through its store in one unit of work. A guide without the block (a module made before it) is left alone and
     * the report says what to add.
     */
    fun noteMirror(
        plan: FilePlan,
        root: Path,
        module: ModuleNames,
        entity: String,
        key: EntityKey?,
        operations: EntityOperations,
    ) {
        if (key == null || operations.create || operations.update) return
        val within = key.within?.let { " within `${it.name}`" } ?: ""
        val line =
            "- `$entity` is a mirror of the other side (key `${key.field.name}`$within): a sync writes it through `${entity}Store` " +
                "(`findByKey`, `add`, `update`, `remove`) in one unit of work; it has no create or update operation."
        noteGuide(plan, root, module, line, "the mirror $entity")
    }

    /**
     * For an owned entity (`--owned`), a line in the generated block of the module's `AGENTS.md`: who sees its rows, and that
     * code with no caller says so. Left alone, with the report naming what to add, where the block is missing or full.
     */
    fun noteOwned(
        plan: FilePlan,
        root: Path,
        module: ModuleNames,
        entity: String,
        plural: String,
        rule: String,
    ) {
        val who = if (rule == EntityField.OWNED_PERSON) "the person who made it" else "the members of its `departmentId`"
        val line =
            "- `$entity` is owned ($rule): a row is seen by $who, or by whoever holds `${module.pascal}.$plural.ReadAll` " +
                "(`.WriteAll` to change what is not theirs); others get 404. Code with no caller: `RecordScopes.runAsSystem { }`."
        noteGuide(plan, root, module, line, "the owned entity $entity")
    }

    fun noteGuide(
        plan: FilePlan,
        root: Path,
        module: ModuleNames,
        line: String,
        subject: String,
    ) {
        val guide = "modules/${module.kebab}/AGENTS.md"
        val text =
            plan.planned(guide)?.let { String(it, Charsets.UTF_8) }
                ?: root.resolve(guide).takeIf(Files::isRegularFile)?.let(Files::readString)
        if (text == null || GUIDE_END !in text) {
            plan.steps +=
                ReportStep("edit", guide, "skipped", "the guide has no generated block ($GUIDE_END): add this line by hand: $line")
        } else if (line !in text) {
            // The block as it will be written: what comes before the end marker, the new line, and the marker itself.
            val grown = (text.substringBefore(GUIDE_END) + line + "\n" + GUIDE_END).toByteArray().size
            if (grown > GUIDE_BUDGET) {
                plan.steps +=
                    ReportStep(
                        "edit",
                        guide,
                        "skipped",
                        "the generated block would pass $GUIDE_BUDGET bytes: add this line to the module's own text: $line",
                    )
            } else {
                plan.edit(guide, text.replace(GUIDE_END, "$line\n$GUIDE_END").toByteArray(), "$subject in the module's guide")
            }
        }
    }

    /** The marker that ends the generated block of a module's AGENTS.md: what the command line adds goes before it. */
    const val GUIDE_END = "<!-- eolent:end -->"

    /** The shortest string key column: the generated test's random keys of this length (16^8 values) do not collide. */
    const val MIN_KEY_LENGTH = 8

    /** The most bytes the generated block of a module's AGENTS.md may take (the module's own text has its own budget). */
    const val GUIDE_BUDGET = 2048
}

/** The template values of an entity's natural key: the store's findByKey, its fake's, the unique index and the key test. */
internal class KeyCode(
    private val entity: String,
    private val variable: String,
    private val key: EntityKey?,
) {
    fun values(): Map<String, String> {
        val key = key ?: return PARTS.associateWith { "" }
        val parts = key.parts
        val params = parts.joinToString(", ") { "${it.name}: ${if (it == key.within) "UUID" else it.type.kotlin}" }
        val within = key.within?.let { " within its ${it.name}" } ?: ""
        val condition = parts.joinToString(" and ") { "r.${it.name} = :${it.name}" }
        val query = "\"select r from ${entity}Row r where $condition\""
        return mapOf(
            "KeyStorePort" to
                """
                |
                |    /**
                |     * The $variable of the current tenant by its key$within (the key the other side names it by), or null: what a
                |     * sync looks up before it adds or changes a row.
                |     */
                |    fun findByKey($params): $entity?
                |
                """.trimMargin(),
            "KeyStore" to
                """
                |
                |    override fun findByKey($params): $entity? =
                |        em
                |            .createQuery($query, ${entity}Row::class.java)
                |
                """.trimMargin() +
                parts.joinToString("") { "            .setParameter(\"${it.name}\", ${it.name})\n" } +
                "            .resultList\n            .firstOrNull()\n            ?.to$entity()\n",
            "MemoryKey" to
                "\n    override fun findByKey($params): $entity? =\n" +
                "        rows.firstOrNull { ${parts.joinToString(" && ") { "it.${it.name} == ${it.name}" }} }\n",
            "KeyTestArgs" to parts.joinToString(", ") { shownValue(it) },
            "KeyMadeCopy" to
                parts.joinToString(", ") { "\"${it.name}\" to made.${it.name}" + if (it.type == FieldType.GUID) ".toString()" else "" },
            "KeyTestCopy" to parts.joinToString(", ") { "\"${it.name}\" to shown[\"${it.name}\"]" },
            "keyColumn" to key.field.column,
            "keyColumns" to (listOf("tenant_id") + parts.map { it.column }).joinToString(", "),
        )
    }

    // The value of a key field in the answer the test read (`shown`), typed as the store takes it.
    private fun shownValue(field: EntityField): String =
        when (field.type) {
            FieldType.INT -> "(shown[\"${field.name}\"] as Number).toInt()"
            FieldType.LONG -> "(shown[\"${field.name}\"] as Number).toLong()"
            FieldType.GUID -> "UUID.fromString(shown[\"${field.name}\"].toString())"
            else -> "shown[\"${field.name}\"] as String"
        }

    companion object {
        private val PARTS =
            listOf("KeyStorePort", "KeyStore", "MemoryKey", "keyColumn", "keyColumns", "KeyTestArgs", "KeyTestCopy", "KeyMadeCopy")

        /** Where a server field starts in a new row: its default, else the type's when it is required, else null. */
        fun serverStart(field: EntityField): String =
            when {
                field.default != null -> "\"${field.default}\""
                field.required -> field.type.default
                else -> "null"
            }
    }
}
