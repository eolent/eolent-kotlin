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
}

/**
 * One field of a generated entity, as `--field name:type[:required|:<length>|:precision=P,S|:ref=Entity]` describes it.
 * [name] is the name in code and on the wire (camelCase); [reference] is the entity of the same module whose id a guid
 * field holds.
 */
internal data class EntityField(
    val name: String,
    val type: FieldType,
    val required: Boolean,
    val length: Int = DEFAULT_LENGTH,
    val precision: Int = DEFAULT_PRECISION,
    val scale: Int = DEFAULT_SCALE,
    val reference: String? = null,
) {
    /** The column (snake_case). */
    val column: String = EntityNames.words(name.replaceFirstChar { it.uppercase(Locale.ROOT) }).joinToString("_")

    /** The Kotlin type of the property: nullable when not required. */
    val kotlinType: String = type.kotlin + if (required) "" else "?"

    companion object {
        const val DEFAULT_LENGTH = 100
        const val MAX_LENGTH = 4000
        const val DEFAULT_PRECISION = 18
        const val DEFAULT_SCALE = 4
        const val MAX_PRECISION = 38
        private val IDENTIFIER = Regex("^[a-z][A-Za-z0-9]*$")
        private val RESERVED = setOf("id", "version", "createdAt", "updatedAt", "tenantId", "etag", "lockVersion")

        // A field's name goes into Kotlin code unescaped, and its column into SQL unquoted: names that are keywords there
        // would generate an application that does not build or a migration that does not run.
        private val KOTLIN_KEYWORDS =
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
            fields.firstOrNull { it.reference != null && it.required }?.let {
                return emptyList<EntityField>() to
                    "\"${it.name}\" refers to ${it.reference}: a reference is optional for now (the generated test creates rows on their own)"
            }
            if (fields.none { it.type == FieldType.STRING && it.required }) {
                return emptyList<EntityField>() to
                    "an entity needs a required text field to name, sort and filter its rows (for example --field name:string:required)"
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
                "required" -> {
                    field.copy(required = true) to null
                }

                "length" -> {
                    val length = option.toIntOrNull()
                    when {
                        field.type != FieldType.STRING -> {
                            null to "a length is for a string field; \"$name\" is $typeText"
                        }

                        length == null || length !in 1..MAX_LENGTH -> {
                            null to
                                "the length of \"$name\" is a whole number from 1 to $MAX_LENGTH"
                        }

                        else -> {
                            field.copy(length = length) to null
                        }
                    }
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
                    val target = option.substringAfter('=')
                    if (field.type == FieldType.GUID && target.matches(Regex("^[A-Z][A-Za-z0-9]*$"))) {
                        field.copy(reference = target) to null
                    } else {
                        null to "ref=Entity is for a guid field and names an entity of the module; \"$name\" has \"$option\""
                    }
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
        private fun parse(text: String): Pair<EntityField?, String?> {
            val parts = text.split(':')
            val name = parts[0].replaceFirstChar { it.lowercase(Locale.ROOT) }
            if (parts.size < 2) return null to "the field \"$text\" is not name:type[:option]... (name: letters and digits)"
            nameProblem(name)?.let { return null to it }
            val type =
                FieldType.entries.firstOrNull { it.name.equals(parts[1], ignoreCase = true) }
                    ?: return null to
                        "the type \"${parts[1]}\" of \"$name\" is not one of string, int, long, decimal, bool, date, datetime, guid"
            var field = EntityField(name, type, required = false)
            val seen = mutableSetOf<String>()
            for (option in parts.drop(2)) {
                val kind =
                    when {
                        option.equals("required", ignoreCase = true) -> "required"
                        option.all(Char::isDigit) && option.isNotEmpty() -> "length"
                        option.startsWith("precision=", ignoreCase = true) -> "precision"
                        option.startsWith("ref=", ignoreCase = true) -> "ref"
                        else -> return null to "the option \"$option\" of \"$name\" is not required, a length, precision=P,S or ref=Entity"
                    }
                if (!seen.add(kind)) return null to "the option $kind of \"$name\" is given twice"
                val (changed, problem) = apply(field, kind, option, parts[1])
                if (problem != null) return null to problem
                field = changed!!
            }
            return field to null
        }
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
internal class EntityCode(
    private val entity: String,
    private val fields: List<EntityField>,
) {
    private val variable = entity.replaceFirstChar { it.lowercase(Locale.ROOT) }

    /** The field that names, sorts and filters the rows: the first required text field. */
    val display: EntityField = fields.first { it.type == FieldType.STRING && it.required }

    /**
     * Whether the naming field gets an index: a btree entry has a size limit (MySQL 3072 bytes, PostgreSQL about 2700) and
     * utf8mb4 takes up to 4 bytes a character, so a longer naming field is left without one (`--field name:string:required:<n>`).
     */
    val displayIndexed: Boolean = display.length <= DISPLAY_INDEX_MAX

    /** The entities whose ids the fields hold. */
    val references: List<String> = fields.mapNotNull { it.reference }.distinct()

    fun values(): Map<String, String> =
        mapOf(
            "display" to display.name,
            "displayColumn" to display.column,
            "firstReference" to (fields.firstOrNull { it.reference != null }?.name ?: ""),
            "DISPLAY" to EntityNames.upperSnake(display.name),
            "DomainProperties" to fields.joinToString("\n") { "    val ${it.name}: ${it.kotlinType}," },
            "DomainConstants" to
                fields
                    .filter { it.type == FieldType.STRING }
                    .joinToString("\n") { "        const val MAX_${EntityNames.upperSnake(it.name)} = ${it.length}" },
            "RowColumns" to
                fields.joinToString(
                    "\n",
                ) { "    ${column(it)} open var ${it.name}: ${it.kotlinType} = ${if (it.required) it.type.default else "null"}," },
            "RowArguments" to fields.joinToString(", ") { "$variable.${it.name}" },
            "RowFields" to fields.joinToString(", ") { it.name },
            "RowUpdates" to fields.joinToString("\n") { "        row.${it.name} = $variable.${it.name}" },
            "CreateValues" to fields.joinToString("\n") { "                ${it.name} = ${read(it, "body")}," },
            "PatchValues" to
                fields.joinToString(
                    "\n",
                ) { "                    ${it.name} = if (\"${it.name}\" in patch) ${read(it, "patch")} else before.${it.name}," },
            "AuditPuts" to fields.joinToString("\n") { "            .put(\"${it.name}\", ${auditValue(it)})" },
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
            "PostgresColumns" to fields.joinToString("\n") { "    ${it.column} ${postgres(it)}${if (it.required) " not null" else ""}," },
            "MysqlColumns" to fields.joinToString("\n") { "    ${it.column} ${mysql(it)}${if (it.required) " not null" else ""}," },
            "TestCreateBody" to
                fields.filter { it.required && it.reference == null }.joinToString(", ") { "\"${it.name}\" to ${sample(it)}" },
        )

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

    private fun read(
        field: EntityField,
        source: String,
    ): String {
        val max =
            when (field.type) {
                FieldType.STRING -> ", $entity.MAX_${EntityNames.upperSnake(field.name)}"
                FieldType.DECIMAL -> ", ${field.precision}, ${field.scale}"
                else -> ""
            }
        val function =
            when (field.type) {
                FieldType.STRING -> "text"
                FieldType.INT -> "int"
                FieldType.LONG -> "long"
                FieldType.DECIMAL -> "decimal"
                FieldType.BOOL -> "bool"
                FieldType.DATE -> "date"
                FieldType.DATETIME -> "instant"
                FieldType.GUID -> "uuid"
            }
        val call = "Fields.$function($source, \"${field.name}\"$max)"
        return if (field.required) "Fields.required($call, \"${field.name}\")" else call
    }

    private fun auditValue(field: EntityField): String {
        val value = "$variable.${field.name}"
        val optional = if (field.required) "" else "?"
        return when (field.type) {
            FieldType.STRING, FieldType.INT, FieldType.LONG, FieldType.DECIMAL, FieldType.BOOL -> value
            else -> "$value$optional.toString()"
        }
    }

    private fun referenceCheck(field: EntityField): String =
        "        $variable.${field.name}?.let { if (!store.exists${field.reference}(it)) Fields.invalid(\"${field.name}\") }"

    private fun postgres(field: EntityField): String =
        when (field.type) {
            FieldType.STRING -> "varchar(${field.length})"
            FieldType.INT -> "integer"
            FieldType.LONG -> "bigint"
            FieldType.DECIMAL -> "numeric(${field.precision}, ${field.scale})"
            FieldType.BOOL -> "boolean"
            FieldType.DATE -> "date"
            FieldType.DATETIME -> "timestamp(6) with time zone"
            FieldType.GUID -> "uuid"
        }

    private fun mysql(field: EntityField): String =
        when (field.type) {
            FieldType.STRING -> "varchar(${field.length})"
            FieldType.INT -> "int"
            FieldType.LONG -> "bigint"
            FieldType.DECIMAL -> "decimal(${field.precision}, ${field.scale})"
            FieldType.BOOL -> "boolean"
            FieldType.DATE -> "date"
            FieldType.DATETIME -> "datetime(6)"
            FieldType.GUID -> "binary(16)"
        }

    private fun sample(field: EntityField): String =
        when (field.type) {
            FieldType.STRING -> "\"a ${field.name}\""
            FieldType.INT, FieldType.LONG -> "1"
            FieldType.DECIMAL -> "\"12.50\""
            FieldType.BOOL -> "true"
            FieldType.DATE -> "\"2026-01-15\""
            FieldType.DATETIME -> "\"2026-01-15T10:00:00Z\""
            FieldType.GUID -> "\"0192f000-0000-7000-8000-000000000001\""
        }
}

/** The longest naming field that is indexed (4 bytes a character fits both databases' index entry limits). */
internal const val DISPLAY_INDEX_MAX = 500
