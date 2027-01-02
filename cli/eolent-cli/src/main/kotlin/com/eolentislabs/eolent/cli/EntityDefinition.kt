package com.eolentislabs.eolent.cli

import java.util.Locale

/** The types a generated field can have (the same names as the .NET command line's). */
internal enum class FieldType(
    val kotlin: String,
    val default: String,
) {
    STRING("String", "\"\""),
    INT("Int", "0"),
    LONG("Long", "0L"),
    DECIMAL("BigDecimal", "BigDecimal.ZERO"),
    BOOL("Boolean", "false"),
    DATE("LocalDate", "LocalDate.EPOCH"),
    DATETIME("Instant", "Instant.EPOCH"),
    GUID("UUID", "UUID(0, 0)"),

    /** A secret of the record: written, never read back (hub spec/settings.md section 2a). */
    SECRET("String", "\"\""),

    /** A JSON field: an object of a shape that is not fixed (hub spec/api-conventions.md section 4). */
    JSON("JsonField", "JsonField.parse(\"{}\")"),
}

/** The name of a group in the web definition: its title's words in camelCase (`Billing address` gives `billingAddress`). */
internal fun groupName(title: String): String =
    title
        .split(' ')
        .filter { it.isNotEmpty() }
        .mapIndexed { at, word ->
            word.replaceFirstChar { if (at == 0) it.lowercase(Locale.ROOT) else it.uppercase(Locale.ROOT) }
        }.joinToString("")

private fun defaultLength(
    type: FieldType,
    long: Boolean,
): Int = if (long || type == FieldType.JSON) EntityField.DEFAULT_TEXT_LENGTH else EntityField.DEFAULT_LENGTH

private fun groupProblem(field: EntityField): String? =
    "\"${field.name}\" is a server field, which no screen shows: it takes no group".takeIf { field.server && field.group != null }

/**
 * One field of a generated entity, as
 * `--field name:type[:required|:<length>|:precision=P,S|:ref=Entity|:values=A|B:default=A|:group=Title]` describes it.
 * [name] is the name in code and on the wire (camelCase); [reference] is the entity of the same module whose
 * id a guid field holds; [values] are the codes a string field takes (a fixed list the code relies on, PascalCase), and
 * [default] the one a new row starts with.
 */
internal data class EntityField(
    val name: String,
    val type: FieldType,
    val required: Boolean,
    val length: Int = DEFAULT_LENGTH,
    val precision: Int = DEFAULT_PRECISION,
    val scale: Int = DEFAULT_SCALE,
    val reference: String? = null,
    /** The add-on's record the field names (`ref=Parties.Company`); [reference] is null then. */
    val addOn: String? = null,
    val values: List<String> = emptyList(),
    val default: String? = null,
    /**
     * Whether only the module writes the field (`server`): it is left out of the create and change requests, their
     * reading, the generated tests' sample bodies and the web definition, and it is in the answer (a booking's status, a
     * supplier's reference, the last error). A new row starts at its default, or at the type's.
     */
    val server: Boolean = false,
    /**
     * The number of `--number`: a server field that a gap-free series of the tenant fills when a new record is saved. It
     * names the row, it is shown read-only and no request holds it.
     */
    val numbered: Boolean = false,
    /**
     * The owner column of `--owned` (`ownerUserId` or `departmentId`): the entity's row class inherits it from
     * `PersonOwnedEntity` or `DepartmentOwnedEntity`, so it is in the domain and the answer but not a column of the row class.
     */
    val owner: Boolean = false,
    /**
     * Whether it is long text (the type `text`): a string of its own limits, with a textarea on the form, that is no column
     * of a list, is left out of the items of a list by the API, never names a row and is no key.
     */
    val long: Boolean = false,
    /** The title of the group of the field on the screens (`group=Billing address`), or null. Only the web definition reads it. */
    val group: String? = null,
    /** Whether the list was asked to sort by it (`sortable`, `--sortable`). */
    val sortable: Boolean = false,
    /** Whether the list was asked to filter by it (`filterable`, `--filterable`). */
    val filterable: Boolean = false,
) {
    /** The column (snake_case). */
    val column: String = EntityNames.words(name.replaceFirstChar { it.uppercase(Locale.ROOT) }).joinToString("_")

    /** Whether the items of a list leave the field out: long text and JSON fields, which only the read of one row has. */
    val unlisted: Boolean = long || type == FieldType.JSON

    /** The Kotlin type of the property: nullable when not required. */
    val kotlinType: String = type.kotlin + if (required) "" else "?"

    companion object {
        /** The field `--owned <rule>` adds: the owner of a person's row (written by the module), the department a client names. */
        fun ownerOf(rule: String): EntityField =
            if (rule == OWNED_PERSON) {
                EntityField("ownerUserId", FieldType.GUID, required = false, server = true, owner = true)
            } else {
                EntityField("departmentId", FieldType.GUID, required = false, owner = true)
            }

        const val OWNED_PERSON = "person"
        const val OWNED_DEPARTMENT = "department"
        const val DEFAULT_LENGTH = 100
        const val MAX_LENGTH = 4000
        const val DEFAULT_TEXT_LENGTH = 20_000

        // The longest a value can be, so that a response with one such field stays within what an Idempotency-Key keeps
        // even when the JSON escapes every character in six bytes.
        const val MAX_TEXT_LENGTH = 40_000
        private val GROUP_TITLE = Regex("^[A-Za-z][A-Za-z0-9]*( [A-Za-z0-9]+)*$")

        const val DEFAULT_PRECISION = 18
        const val DEFAULT_SCALE = 4
        const val MAX_PRECISION = 38
        private val SECRET_SUFFIXES = listOf("Password", "Secret", "Token", "ApiKey", "PrivateKey")
        private val IDENTIFIER = Regex("^[a-z][A-Za-z0-9]*$")
        private val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
        private val RESERVED = setOf("id", "version", "createdAt", "updatedAt", "tenantId", "etag", "lockVersion")

        // A field's name goes into Kotlin code unescaped, and its column into SQL unquoted: names that are keywords there
        // would generate an application that does not build or a migration that does not run.
        val KOTLIN_KEYWORDS =
            (
                "as break class continue do else false for fun if in interface is null object package return super this " +
                    "throw true try typealias typeof val var when while"
            ).split(' ').toSet()
        private val SQL_KEYWORDS =
            (
                "all analyse analyze and any array as asc asymmetric between both by case cast change check collate column " +
                    "condition constraint create cross current_date current_role current_time current_timestamp current_user " +
                    "database default delete desc describe distinct div do drop else end except exists explain false fetch for " +
                    "foreign from full grant group having ilike in index inner insert int integer intersect interval into is join " +
                    "key keys lateral leading left like limit lock long match natural not null offset on only option or order outer " +
                    "overlaps placing primary range rank read references release rename repeat replace require return revoke right " +
                    "row rows schema select session_user set show similar some symmetric table then to trailing true union unique " +
                    "update usage use user using values variadic verbose when where window with"
            ).split(' ').toSet()

        /** The fields of `--field` options, or the one field `name:string:required:200` when none is given. */
        fun parseAll(texts: List<String>): Pair<List<EntityField>, String?> {
            if (texts.isEmpty()) return listOf(EntityField("name", FieldType.STRING, required = true, length = 200)) to null
            val fields = mutableListOf<EntityField>()
            for (text in texts) {
                val (field, problem) = parse(text)
                if (problem != null) return emptyList<EntityField>() to problem
                if (fields.any { it.name == field!!.name }) {
                    return emptyList<EntityField>() to
                        "the field \"${field!!.name}\" is given twice"
                }
                fields += field!!
            }
            // A secret shows as <name>IsSet in the API, so no other field may have that name.
            fields.firstOrNull { it.type == FieldType.SECRET && fields.any { other -> other.name == "${it.name}IsSet" } }?.let {
                return emptyList<EntityField>() to
                    "the secret \"${it.name}\" shows as ${it.name}IsSet, which is also a field; choose another name"
            }
            return fields to null
        }

        private fun apply(
            field: EntityField,
            kind: String,
            option: String,
            typeText: String,
        ): Pair<EntityField?, String?> {
            val name = field.name
            return when (kind) {
                "required", "server", "sortable", "filterable" -> {
                    withFlag(field, kind) to null
                }

                "length" -> {
                    withLength(field, option, typeText)
                }

                "group" -> {
                    val title = option.substringAfter('=')
                    if (title.matches(GROUP_TITLE)) {
                        field.copy(group = title) to null
                    } else {
                        null to
                            "group=Title is the title of a group of the form: letters, digits and single spaces, starting with a " +
                            "letter (\"group=Billing address\", quoted in a shell); \"$name\" has \"$option\""
                    }
                }

                "values" -> {
                    withValues(field, option, typeText)
                }

                "default" -> {
                    field.copy(default = option.substringAfter('=')) to null
                }

                "precision" -> {
                    val numbers = option.substringAfter('=').split(',').mapNotNull { it.toIntOrNull() }
                    if (field.type == FieldType.DECIMAL && validPrecision(numbers)) {
                        field.copy(precision = numbers[0], scale = numbers[1]) to null
                    } else {
                        null to "precision=P,S is for a decimal field (1 <= P <= $MAX_PRECISION, 0 <= S <= P); \"$name\" has \"$option\""
                    }
                }

                else -> {
                    withReference(field, option)
                }
            }
        }

        private fun withReference(
            field: EntityField,
            option: String,
        ): Pair<EntityField?, String?> {
            val target = option.substringAfter('=')
            return when {
                field.type == FieldType.GUID && target.matches(PASCAL) -> {
                    field.copy(reference = target) to null
                }

                field.type == FieldType.GUID && target in AddOnReference.KNOWN -> {
                    field.copy(addOn = target) to null
                }

                else -> {
                    null to
                        "ref=Entity is for a guid field and names an entity of the module, or an add-on's record " +
                        "(${AddOnReference.KNOWN.keys.joinToString()}); \"${field.name}\" has \"$option\""
                }
            }
        }

        private fun withLength(
            field: EntityField,
            option: String,
            typeText: String,
        ): Pair<EntityField?, String?> {
            val length = option.toIntOrNull()
            val json = field.type == FieldType.JSON
            val limit = if (field.long || json) MAX_TEXT_LENGTH else MAX_LENGTH
            return when {
                field.type != FieldType.STRING && !json -> {
                    null to "a length is for a string field; \"${field.name}\" is $typeText"
                }

                length == null || length !in 1..limit -> {
                    null to
                        "the length of \"${field.name}\" is a whole number from 1 to $limit" +
                        when {
                            json -> ", the longest JSON field"
                            field.long -> ", the longest long text"
                            else -> "; for a longer text give the type text (${field.name}:text, up to $MAX_TEXT_LENGTH characters)"
                        }
                }

                else -> {
                    field.copy(length = length) to null
                }
            }
        }

        private fun withValues(
            field: EntityField,
            option: String,
            typeText: String,
        ): Pair<EntityField?, String?> {
            val codes = option.substringAfter('=').split('|')
            val name = field.name
            return when {
                field.type != FieldType.STRING || field.long -> {
                    null to "values are for a string field; \"$name\" is $typeText"
                }

                codes.any { !it.matches(PASCAL) } -> {
                    null to "the values of \"$name\" are PascalCase codes joined by | (values=Open|InProgress|Closed)"
                }

                codes.toSet().size != codes.size -> {
                    null to "a value of \"$name\" is given twice"
                }

                else -> {
                    field.copy(values = codes) to null
                }
            }
        }

        private fun validPrecision(numbers: List<Int>): Boolean =
            numbers.size == 2 && numbers[0] in 1..MAX_PRECISION && numbers[1] in 0..numbers[0]

        private fun nameProblem(name: String): String? {
            val column = EntityNames.words(name.replaceFirstChar { it.uppercase(Locale.ROOT) }).joinToString("_")
            return when {
                !name.matches(IDENTIFIER) -> {
                    "the field name \"$name\" is not letters and digits starting with a letter"
                }

                name in RESERVED -> {
                    "\"$name\" is a field of every entity; choose another name"
                }

                name in KOTLIN_KEYWORDS || column in SQL_KEYWORDS -> {
                    "\"$name\" is a keyword of Kotlin or SQL; choose another name (for example \"${name}Value\")"
                }

                else -> {
                    null
                }
            }
        }

        @Suppress("ReturnCount")
        fun parse(text: String): Pair<EntityField?, String?> {
            val parts = text.split(':')
            val name = parts[0].replaceFirstChar { it.lowercase(Locale.ROOT) }
            if (parts.size < 2) return null to "the field \"$text\" is not name:type[:option]... (name: letters and digits)"
            nameProblem(name)?.let { return null to it }
            val long = parts[1].equals("text", ignoreCase = true)
            val type =
                FieldType.entries.firstOrNull { it.name.equals(if (long) "string" else parts[1], ignoreCase = true) }
                    ?: return null to
                        "the type \"${parts[1]}\" of \"$name\" is not one of string, text, int, long, decimal, bool, date, datetime, " +
                        "guid, secret, json"
            if (type == FieldType.SECRET) return secret(name, parts.drop(2))
            var field = EntityField(name, type, required = false, length = defaultLength(type, long), long = long)
            val seen = mutableSetOf<String>()
            for (option in parts.drop(2)) {
                val kind =
                    kindOf(option) ?: return null to
                        "the option \"$option\" of \"$name\" is not required, server, sortable, filterable, a length, precision=P,S, " +
                        "ref=Entity, values=A|B, " +
                        "default=A or group=Title"
                if (!seen.add(kind)) return null to "the option $kind of \"$name\" is given twice"
                val (changed, problem) = apply(field, kind, option, parts[1])
                if (problem != null) return null to problem
                field = changed!!
            }
            val problem = optionsProblem(field)
            return problem?.let { null to it } ?: (field to null)
        }

        private fun secret(
            name: String,
            options: List<String>,
        ): Pair<EntityField?, String?> =
            when {
                SECRET_SUFFIXES.none { name.endsWith(it, ignoreCase = true) } -> {
                    null to
                        "the secret \"$name\" must have a name that ends in ${SECRET_SUFFIXES.joinToString()}, so that the audit log redacts it"
                }

                options.size > 1 || options.any { !it.equals("required", ignoreCase = true) } -> {
                    null to "a secret takes no option but required; \"$name\" has \"${options.joinToString(":")}\""
                }

                else -> {
                    EntityField(name, FieldType.SECRET, required = options.isNotEmpty(), length = MAX_LENGTH) to null
                }
            }

        private fun kindOf(option: String): String? =
            when {
                option.equals("required", ignoreCase = true) -> {
                    "required"
                }

                option.equals("server", ignoreCase = true) -> {
                    "server"
                }

                option.equals("sortable", ignoreCase = true) -> {
                    "sortable"
                }

                option.equals("filterable", ignoreCase = true) -> {
                    "filterable"
                }

                option.all(Char::isDigit) && option.isNotEmpty() -> {
                    "length"
                }

                else -> {
                    listOf(
                        "precision",
                        "ref",
                        "values",
                        "default",
                        "group",
                    ).firstOrNull { option.startsWith("$it=", ignoreCase = true) }
                }
            }
    }
}

// What the options of a field say that does not fit together, once all of them are read.
private fun optionsProblem(field: EntityField): String? = groupProblem(field) ?: valuesProblem(field) ?: FieldQueries.problem(field)

private fun withFlag(
    field: EntityField,
    kind: String,
): EntityField =
    when (kind) {
        "required" -> field.copy(required = true)
        "server" -> field.copy(server = true)
        "sortable" -> field.copy(sortable = true)
        else -> field.copy(filterable = true)
    }

// Checked once every option is read: the length may come after the values.
private fun valuesProblem(field: EntityField): String? =
    when {
        field.default != null && field.default !in field.values -> {
            "the default of \"${field.name}\" is one of its values (values=A|B:default=A)"
        }

        field.values.any { it.length > field.length } -> {
            "a value of \"${field.name}\" is longer than its length ${field.length}"
        }

        else -> {
            null
        }
    }

/** Names derived from PascalCase. */
internal object EntityNames {
    fun words(pascal: String): List<String> =
        Regex("[A-Z][a-z0-9]*|[a-z0-9]+").findAll(pascal).map { it.value.lowercase(Locale.ROOT) }.toList()

    fun camel(kebab: String): String =
        kebab.split('-').mapIndexed { i, w -> if (i == 0) w else w.replaceFirstChar { it.uppercase(Locale.ROOT) } }.joinToString("")

    fun upperSnake(name: String): String =
        words(name.replaceFirstChar { it.uppercase(Locale.ROOT) }).joinToString("_").uppercase(Locale.ROOT)
}

/**
 * The parts of an entity's code that depend on its fields, written by the generator (the templates have no loops):
 * each is a template value, named as the templates use it.
 */
@Suppress("TooManyFunctions")
internal class EntityCode(
    private val entity: String,
    val fields: List<EntityField>,
    /** Where the entity is in the API, and its name in the code. */
    val route: ApiRoute,
    val key: EntityKey? = null,
    /** The rule of `--owned` (`person` or `department`), or null. */
    val owned: String? = null,
) {
    /** The fields of the row class: the owner column of `--owned` is inherited from the row's base class. */
    private val rowFields: List<EntityField> = fields.filter { !it.owner }

    /** The fields a client writes: all but the server ones, in their order. */
    val clientFields: List<EntityField> = fields.filter { !it.server }

    /** The fields of fixed values that a client writes. */
    val clientValueFields: List<EntityField> = clientFields.filter { it.values.isNotEmpty() }

    private val variable = route.variable

    /** What names a row. */
    val name = RowName(entity, fields, key)

    /** The field of `--number`, or null. */
    val numberField: EntityField? = fields.firstOrNull { it.numbered }

    /** The fields of fixed values. */
    val valueFields: List<EntityField> = fields.filter { it.values.isNotEmpty() }

    /** The secrets of the record: protected, written and never read back. */
    val secrets: List<EntityField> = fields.filter { it.type == FieldType.SECRET }

    /** The entities whose ids the fields hold. */
    val references: List<String> = fields.mapNotNull { it.reference }.distinct()

    fun values(): Map<String, String> =
        fieldValues() + referenceValues() + KeyCode(entity, variable, key).values() + secretValues(entity, variable, fields) +
            name.values()

    private fun fieldValues(): Map<String, String> =
        mapOf(
            "firstReference" to (fields.firstOrNull { it.reference != null }?.name ?: ""),
            "valuesField" to (clientValueFields.firstOrNull()?.name ?: ""),
            "defaultField" to (clientFields.firstOrNull { it.default != null }?.name ?: ""),
            "defaultValue" to (clientFields.firstOrNull { it.default != null }?.default ?: ""),
            // What the API shows: a secret only as whether it is set.
            "ResponseFields" to
                fields.joinToString { "\"${it.name}${if (it.type == FieldType.SECRET) "IsSet" else ""}\"" },
            "DomainProperties" to fields.joinToString("\n") { domainProperty(it) },
            "DomainConstants" to
                fields
                    .filter { it.type == FieldType.STRING || it.type == FieldType.SECRET || it.type == FieldType.JSON }
                    .joinToString("\n") { "        const val MAX_${EntityNames.upperSnake(it.name)} = ${it.length}" } +
                valueFields.joinToString("") { valuesConstant(it) },
            "RowColumns" to rowFields.joinToString("\n") { rowColumn(it) },
            "RowArguments" to
                rowFields.joinToString(", ") { "$variable.${it.name}" + if (it.numbered) ".ifEmpty { null }" else "" },
            "RowNumberInit" to numberField?.let { ".also { row -> row.numbering = $variable }" }.orEmpty(),
            "numberName" to numberField?.name.orEmpty(),
            "SequencesArgument" to if (numberField != null) ", sequences" else "",
            "numberColumn" to numberField?.column.orEmpty(),
            "numberSeriesEntity" to entity.lowercase(Locale.ROOT),
            "RowOwnerInit" to
                fields.filter { it.owner }.joinToString("") { ".also { row -> row.${it.name} = $variable.${it.name} }" },
            "RowFields" to fields.joinToString(", ") { it.name + if (it.numbered) ".orEmpty()" else "" },
            "RowUpdates" to fields.filter { !it.numbered }.joinToString("\n") { "        row.${it.name} = $variable.${it.name}" },
            "CreateValues" to
                fields.joinToString(
                    "\n",
                ) { "                ${it.name} = ${createValue(it)}," },
            "PatchValues" to
                clientFields.joinToString(
                    "\n",
                ) {
                    "                    ${it.name} = if (\"${it.name}\" in patch) ${patchValue(it)} else before.${it.name},"
                },
            "AuditPuts" to fields.joinToString("\n") { auditPut(it) },
            "ReferenceChecks" to fields.filter { it.reference != null }.joinToString("\n") { referenceCheck(it) },
            "StorePortReferences" to
                references.joinToString("\n\n") {
                    "    /** Whether a ${EntityNames.words(
                        it,
                    ).joinToString(" ")} with this id exists in the current tenant. */\n    fun exists$it(id: UUID): Boolean"
                },
            "StoreReferences" to
                references.joinToString("\n\n") {
                    "    override fun exists$it(id: UUID): Boolean = em.find(${it}Row::class.java, id) != null"
                },
            "PostgresColumns" to fields.joinToString("\n") { "    ${it.column} ${postgres(it)}${notNull(it)}," },
            "MysqlColumns" to fields.joinToString("\n") { "    ${it.column} ${mysql(it)}${notNull(it)}," },
        )

    // The number is a var: the data layer gives it to the saved row, which hands it on to the record the caller holds.
    private fun domainProperty(field: EntityField): String =
        if (field.numbered) {
            "    /** Taken from the gap-free series when the record is saved; no request holds it. */\n" +
                "    var ${field.name}: String = \"\","
        } else {
            "    val ${field.name}: ${field.kotlinType},"
        }

    // The number's column is nullable: a row is inserted before the series gives it, in the same transaction.
    private fun rowColumn(field: EntityField): String {
        if (field.numbered) {
            val length = "$entity.MAX_${EntityNames.upperSnake(field.name)}"
            return "    @field:Column(name = \"${field.column}\", length = $length) open var ${field.name}: String? = null,"
        }
        val initial = if (field.required) field.type.default else "null"
        return "    ${column(field)} open var ${field.name}: ${field.kotlinType} = $initial,"
    }

    private fun notNull(field: EntityField): String = if (field.required && !field.numbered) " not null" else ""

    // The column is nullable: a row without a number (one that was there before the series, or a create, which records its
    // entry first) leaves it out instead of saying "". A JSON field goes in as one value without its secret members.
    private fun auditPut(field: EntityField): String {
        if (field.type == FieldType.JSON) {
            val optional = if (field.required) "" else "?"
            return "            .apply { replace(\"${field.name}\", $variable.${field.name}$optional.audited()) }"
        }
        val put = "put(\"${field.name}\", ${auditValue(field)})"
        return if (field.numbered) {
            "            .also { if ($variable.${field.name}.isNotEmpty()) it.$put }"
        } else {
            "            .$put"
        }
    }

    // What a new row starts with: the caller owns a person's row, a client names the department of a department's row.
    private fun createValue(field: EntityField): String =
        when {
            field.owner && field.server -> "RecordScopes.current?.takeUnless { scope -> scope.system }?.userId"
            field.owner -> "RecordOwnership.chooseDepartment(departments, WRITE_ALL, ${read(field, "body", create = true)})"
            field.numbered -> "\"\""
            field.server -> KeyCode.serverStart(field)
            else -> read(field, "body", create = true)
        }

    // The department of a row changes only as a gift of the row (the entity's writeAll), never to nothing.
    private fun patchValue(field: EntityField): String =
        if (field.owner) {
            "RecordOwnership.giveAway(departments, WRITE_ALL, before.${field.name}, ${read(field, "patch")})"
        } else {
            read(field, "patch", id = "before.id")
        }

    private fun column(field: EntityField): String {
        val name = "name = \"${field.column}\", nullable = ${!field.required}"
        val extra =
            when (field.type) {
                FieldType.STRING -> ", length = $entity.MAX_${EntityNames.upperSnake(field.name)}"
                FieldType.DECIMAL -> ", precision = ${field.precision}, scale = ${field.scale}"
                else -> ""
            }
        return "@field:Column($name$extra)"
    }

    internal fun read(
        field: EntityField,
        source: String,
        create: Boolean = false,
        id: String = "id",
    ): String {
        if (field.type == FieldType.SECRET) return readSecret(entity, field, source, id)
        if (field.type == FieldType.JSON) {
            val json = "JsonField.read($source[\"${field.name}\"], \"/${field.name}\", $entity.MAX_${EntityNames.upperSnake(field.name)})"
            return if (field.required) "Fields.required($json, \"${field.name}\")" else json
        }
        val max =
            when (field.type) {
                FieldType.STRING -> ", $entity.MAX_${EntityNames.upperSnake(field.name)}"
                FieldType.DECIMAL -> ", ${field.precision}, ${field.scale}"
                else -> ""
            }
        val read = "Fields.${reader(field.type)}($source, \"${field.name}\"$max)"
        // A field of values takes one of its codes (a blank text is not one), and a create without it its default.
        val checked =
            if (field.values.isEmpty()) {
                read
            } else {
                "$read.also { if ($source[\"${field.name}\"] != null && (it == null || it !in $entity.${EntityNames.upperSnake(
                    field.name,
                )}_VALUES)) " +
                    "Fields.invalid(\"${field.name}\") }"
            }
        val call = if (create && field.default != null) "$checked ?: \"${field.default}\"" else checked
        return if (field.required) "Fields.required($call, \"${field.name}\")" else call
    }

    private fun reader(type: FieldType): String =
        when (type) {
            FieldType.STRING -> "text"
            FieldType.DATETIME -> "instant"
            FieldType.GUID -> "uuid"
            else -> type.name.lowercase(Locale.ROOT)
        }

    private fun auditValue(field: EntityField): String {
        val value = "$variable.${field.name}"
        val optional = if (field.required) "" else "?"
        return when (field.type) {
            FieldType.STRING, FieldType.SECRET, FieldType.INT, FieldType.LONG, FieldType.DECIMAL, FieldType.BOOL -> value
            else -> "$value$optional.toString()"
        }
    }

    private fun referenceCheck(field: EntityField): String =
        if (field.required) {
            "        if (!store.exists${field.reference}($variable.${field.name})) Fields.invalid(\"${field.name}\")"
        } else {
            "        $variable.${field.name}?.let { if (!store.exists${field.reference}(it)) Fields.invalid(\"${field.name}\") }"
        }

    private fun postgres(field: EntityField): String =
        when (field.type) {
            FieldType.STRING -> "varchar(${field.length})"
            FieldType.SECRET -> "text"
            FieldType.INT -> "integer"
            FieldType.LONG -> "bigint"
            FieldType.DECIMAL -> "numeric(${field.precision}, ${field.scale})"
            FieldType.BOOL -> "boolean"
            FieldType.DATE -> "date"
            FieldType.DATETIME -> "timestamp(6) with time zone"
            FieldType.GUID -> "uuid"
            FieldType.JSON -> "jsonb"
        }

    private fun mysql(field: EntityField): String =
        when (field.type) {
            // A long text does not fit a row of MySQL as varchar (utf8mb4, at most 65,535 bytes a row).
            FieldType.STRING -> if (field.long) "mediumtext" else "varchar(${field.length})"

            FieldType.SECRET -> "text"

            FieldType.INT -> "int"

            FieldType.LONG -> "bigint"

            FieldType.DECIMAL -> "decimal(${field.precision}, ${field.scale})"

            FieldType.BOOL -> "boolean"

            FieldType.DATE -> "date"

            FieldType.DATETIME -> "datetime(6)"

            FieldType.GUID -> "binary(16)"

            FieldType.JSON -> "json"
        }

    private fun valuesConstant(field: EntityField): String {
        val codes = field.values.joinToString(", ", "setOf(", ")") { "\"$it\"" }
        return "\n\n        /** The codes of ${field.name}: the code relies on them, so a change is one of the code and the rows. */" +
            "\n        val ${EntityNames.upperSnake(field.name)}_VALUES: Set<String> = $codes"
    }

    /** The values of the reference fields: each is a list filter, and a required one must name a row of the tenant. */
    private fun referenceValues(): Map<String, String> {
        // The owner's column (--owned) is a list filter like a reference, so that Mine can be a filter of the server.
        val referring = fields.filter { it.reference != null || it.owner }
        return mapOf(
            "ReferenceFilters" to referring.joinToString("") { ", ListFilter(\"${it.name}\", ListFilterType.UUID)" },
            "ReferenceFilterArguments" to
                referring.joinToString("\n") {
                    val read = """request.equal["${it.name}"].orEmpty().map { it as UUID }"""
                    "                ${it.name}s = $read,"
                },
            "MemoryReferences" to
                references.joinToString("") {
                    val own = if (it == entity) " || rows.any { row -> row.id == id }" else ""
                    "\n    /** The ids of the ${EntityNames.words(it).joinToString(" ")} rows a test makes exist. */\n" +
                        "    val existing$it: MutableSet<UUID> = mutableSetOf()\n\n" +
                        "    override fun exists$it(id: UUID): Boolean = id in existing$it$own\n"
                },
            "QueryReferences" to referring.joinToString("\n") { "    val ${it.name}s: List<UUID> = emptyList()," },
            "ReferenceConditions" to
                referring.joinToString("\n") {
                    """
                    |        if (query.${it.name}s.isNotEmpty()) {
                    |            conditions += "r.${it.name} in :${it.name}s"
                    |            parameters["${it.name}s"] = query.${it.name}s
                    |        }
                    """.trimMargin()
                },
        )
    }
}

// "a <name>", else as much of the name as the field takes.
private fun testText(field: EntityField): String = "a ${field.name}".takeIf { it.length <= field.length } ?: field.name.take(field.length)

/** Each word the generated test names a row with, and the letter that stands for it in a short naming field. */
private val TEST_NAMES =
    mapOf(
        "first" to "f",
        "second" to "s",
        "renamed" to "r",
        "gone" to "g",
        "fixed" to "i",
        "none" to "n",
        "valued" to "v",
        "changing" to "c",
        "defaulted" to "d",
        "orphan" to "o",
        "referring" to "p",
        "other" to "h",
        "isolated" to "l",
        "taken" to "t",
        "refused" to "u",
        "secret" to "k",
        "wanted" to "w",
        "also" to "a",
        "keyed" to "y",
        "twin" to "b",
        "unlisted" to "e",
        // Each row a test makes has its own text: a key that names the row (the naming field) is unique, so no two tests may make a
        // row with the same one. These are the owned entity's tests, which would otherwise repeat the texts above.
        "shown" to "j",
        "seen" to "m",
        "mine" to "q",
        "shifted" to "x",
        "retitled" to "z",
        "reissued" to "1",
        "hidden" to "2",
        "rival" to "3",
        "kept" to "4",
        "vanished" to "5",
    )

// The texts the generated test gives the naming field. They are words, and one letter each where the field is too
// short for the longest of them: distinct either way, and the search finds the first row only.
internal fun testNames(length: Int): Map<String, String> {
    val short = length < TEST_NAMES.keys.maxOf { it.length }
    val names =
        TEST_NAMES.entries.associate { (word, letter) ->
            "Test" + word.replaceFirstChar { it.uppercase(Locale.ROOT) } to if (short) letter else word
        }
    return names + ("TestSearch" to if (short) TEST_NAMES.getValue("first").uppercase(Locale.ROOT) else "IRS")
}

/** A decimal that fits precision [precision] and scale [scale]: 12.50 when that does, else the nearest that does. */
internal fun decimalSample(
    precision: Int,
    scale: Int,
): String {
    val integerDigits = precision - scale
    return when {
        scale == 0 -> "12".take(precision)
        integerDigits == 0 -> "0.5"
        integerDigits == 1 -> "1.50"
        else -> "12.50"
    }
}

/** A value of [field] that the generated test sends. */
internal fun testSample(field: EntityField): String =
    when (field.type) {
        FieldType.STRING -> "\"${field.default ?: field.values.firstOrNull() ?: testText(field)}\""
        FieldType.SECRET -> "\"sample-secret-1\""
        FieldType.INT, FieldType.LONG -> "1"
        FieldType.DECIMAL -> "\"${decimalSample(field.precision, field.scale)}\""
        FieldType.BOOL -> "true"
        FieldType.DATE -> "\"2026-01-15\""
        FieldType.DATETIME -> "\"2026-01-15T10:00:00Z\""
        FieldType.GUID -> "\"0192f000-0000-7000-8000-000000000001\""
        FieldType.JSON -> "mapOf(\"size\" to 1)"
    }

/** The longest naming field that is indexed (4 bytes a character fits both databases' index entry limits). */
internal const val DISPLAY_INDEX_MAX = 500
