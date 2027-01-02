package com.eolentislabs.eolent.cli.db

import tools.jackson.core.JacksonException
import tools.jackson.core.json.JsonReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Reads and writes the report and reads the description. The report is written byte for byte as eolent-dotnet writes it
 * (System.Text.Json, indented by two spaces, only what JSON itself asks to be escaped): the same database then gives the
 * same file from both tools.
 */
@Suppress("TooManyFunctions") // One reader and writer of the whole format, field by field.
internal object ReportJson {
    private val strict: JsonMapper = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()

    private val lenient: JsonMapper =
        JsonMapper
            .builder()
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA, JsonReadFeature.ALLOW_JAVA_COMMENTS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()

    fun write(report: ImportReport): String = buildString { value(tree(report), "") }.plus("\n")

    fun read(
        json: String,
        file: String,
    ): ImportReport {
        val report =
            parse(strict, json) { line, cause ->
                ImportException("$file is not a valid report (line $line): correct it or move it away", cause)
            }.let { root ->
                try {
                    report(Node(root))
                } catch (exception: WrongShape) {
                    throw ImportException("$file is not a valid report (${exception.message}): correct it or move it away", exception)
                }
            }
        if (report.formatVersion != ImportReport.CURRENT_FORMAT) {
            throw ImportException("$file has another format version than this tool writes")
        }
        return report
    }

    fun readDescription(
        json: String,
        file: String,
    ): ImportDescription {
        val root = parse(lenient, json) { line, cause -> ImportException("$file is not a description (line $line)", cause) }
        return try {
            description(Node(root))
        } catch (exception: WrongShape) {
            throw ImportException("$file is not a description (${exception.message})", exception)
        }
    }

    private fun parse(
        mapper: JsonMapper,
        json: String,
        refuse: (Int, Throwable) -> ImportException,
    ): JsonNode =
        try {
            mapper.readTree(json.removePrefix("\uFEFF"))
        } catch (exception: JacksonException) {
            throw refuse(exception.location?.lineNr ?: 1, exception)
        }

    // Writing.

    private fun StringBuilder.value(
        value: Any?,
        indent: String,
    ) {
        when (value) {
            null -> {
                append("null")
            }

            is String -> {
                text(value)
            }

            is Map<*, *> -> {
                block(value.entries.toList(), indent, '{', '}') { (name, item), inner ->
                    text(name as String)
                    append(": ")
                    value(item, inner)
                }
            }

            is List<*> -> {
                block(value, indent, '[', ']') { item, inner -> value(item, inner) }
            }

            else -> {
                append(value)
            }
        }
    }

    private fun <T> StringBuilder.block(
        items: List<T>,
        indent: String,
        open: Char,
        close: Char,
        item: StringBuilder.(T, String) -> Unit,
    ) {
        append(open)
        val inner = "$indent  "
        items.forEachIndexed { index, one ->
            if (index > 0) append(',')
            append('\n').append(inner)
            item(one, inner)
        }
        if (items.isNotEmpty()) append('\n').append(indent)
        append(close)
    }

    private fun StringBuilder.text(value: String) {
        append('"')
        value.forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\u000C' -> append("\\f")
                '\r' -> append("\\r")
                else -> if (escaped(char)) append("\\u%04X".format(char.code)) else append(char)
            }
        }
        append('"')
    }

    // What System.Text.Json's relaxed encoder still escapes: controls, private use, unassigned, other spaces and line
    // separators, the byte order mark, and both halves of a character beyond the basic plane.
    private fun escaped(char: Char): Boolean =
        char.isSurrogate() ||
            char == '\uFEFF' ||
            (char != ' ' && char.category in ESCAPED_CATEGORIES)

    private val ESCAPED_CATEGORIES =
        setOf(
            CharCategory.CONTROL,
            CharCategory.PRIVATE_USE,
            CharCategory.UNASSIGNED,
            CharCategory.SPACE_SEPARATOR,
            CharCategory.LINE_SEPARATOR,
            CharCategory.PARAGRAPH_SEPARATOR,
        )

    // A map that leaves out what is null or false, where .NET leaves it out.
    private class Fields {
        val map = linkedMapOf<String, Any?>()

        fun put(
            name: String,
            value: Any?,
        ) {
            map[name] = value
        }

        fun putIfThere(
            name: String,
            value: Any?,
        ) {
            if (value != null && value != false) map[name] = value
        }
    }

    private fun fields(build: Fields.() -> Unit): Map<String, Any?> = Fields().apply(build).map

    private fun tree(report: ImportReport) =
        fields {
            put("formatVersion", report.formatVersion)
            put("module", report.module)
            put("database", report.database)
            put("serverVersion", report.serverVersion)
            putIfThere("driver", report.driver)
            put("schema", report.schema)
            put("django", report.django)
            put(
                "compatibility",
                report.compatibility.map {
                    fields {
                        put("id", it.id)
                        put("question", it.question)
                        put("answer", it.answer)
                        put("why", it.why)
                    }
                },
            )
            put("entities", report.entities.map(::tree))
            report.labels?.let { put("labels", tree(it)) }
            put("tables", report.tables.map(::tree))
            put(
                "space",
                fields {
                    put("note", report.space.note)
                    put("extraBytes", report.space.extraBytes)
                    put(
                        "tables",
                        report.space.tables.map {
                            fields {
                                put("table", it.table)
                                put("rows", it.rows)
                                put("bytes", it.bytes)
                                put("extraBytes", it.extraBytes)
                            }
                        },
                    )
                },
            )
            put("grants", report.grants)
            put("risks", report.risks)
            put("problems", report.problems)
        }

    private fun tree(labels: ReportLabels) =
        fields {
            put("language", labels.language)
            put("entities", trees(labels.entities))
            put("fields", labels.fields.toMap())
            labels.given?.let { given ->
                put(
                    "given",
                    fields {
                        put("entities", trees(given.entities))
                        put("fields", given.fields.toMap())
                    },
                )
            }
        }

    private fun trees(entities: Map<String, ReportEntityLabel>) =
        entities.mapValues { (_, said) ->
            fields {
                put("one", said.one)
                put("many", said.many)
            }
        }

    private fun tree(entity: ReportEntity) =
        fields {
            put("name", entity.name)
            put("plural", entity.plural)
            put("root", entity.root)
            put("requiredParts", entity.requiredParts)
            put(
                "optionalParts",
                entity.optionalParts.map {
                    fields {
                        put("table", it.table)
                        put("chosenBy", it.chosenBy)
                        put("value", it.value)
                    }
                },
            )
            putIfThere("rootOnly", entity.rootOnly)
            put(
                "writing",
                fields {
                    put("enabled", entity.writing.enabled)
                    put("otherApplicationKeepsOtherDataUpToDate", entity.writing.otherApplicationKeepsOtherDataUpToDate)
                    put("otherApplicationStoppedWriting", entity.writing.otherApplicationStoppedWriting)
                },
            )
            put("delete", entity.delete)
            put("displayField", entity.displayField)
            putIfThere("columns", entity.columns)
            putIfThere("searchBy", entity.searchBy)
            putIfThere("sortBy", entity.sortBy)
            putIfThere("filterBy", entity.filterBy)
            putIfThere("note", entity.note)
        }

    private fun tree(table: ReportTable) =
        fields {
            put("table", table.table)
            put("decision", table.decision)
            put("reason", table.reason)
            putIfThere("comment", table.comment)
            put("rows", table.rows)
            put("rowsExact", table.rowsExact)
            put("bytes", table.bytes)
            putIfThere("engine", table.engine)
            putIfThere(
                "key",
                table.key?.let {
                    fields {
                        put("column", it.column)
                        put("type", it.type)
                        put("databaseType", it.databaseType)
                        put("generated", it.generated)
                        putIfThere("fromDefault", it.fromDefault)
                        putIfThere(
                            "shown",
                            it.shown?.let { shown ->
                                fields {
                                    put("answer", shown.answer)
                                    put("property", shown.property)
                                }
                            },
                        )
                    }
                },
            )
            putIfThere(
                "adoption",
                table.adoption?.let {
                    fields {
                        put("identifier", it.identifier)
                        put("version", it.version)
                    }
                },
            )
            putIfThere("rowsWithoutPart", table.rowsWithoutPart)
            putIfThere("triggers", table.triggers)
            putIfThere("checks", table.checks)
            putIfThere("unique", table.unique)
            putIfThere("indexed", table.indexed)
            put("columns", table.columns.map(::tree))
        }

    private fun tree(declared: ReportDeclaredReference) =
        fields {
            put("table", declared.table)
            put("answer", declared.answer)
            putIfThere("rowsWithoutTarget", declared.rowsWithoutTarget)
        }

    private fun tree(column: ReportColumn) =
        fields {
            put("column", column.column)
            put("databaseType", column.databaseType)
            put("nullable", column.nullable)
            putIfThere("default", column.default)
            put("use", column.use)
            putIfThere("reason", column.reason)
            putIfThere("property", column.property)
            putIfThere("type", column.type)
            putIfThere("length", column.length)
            putIfThere("precision", column.precision)
            putIfThere("scale", column.scale)
            putIfThere("zone", column.zone)
            putIfThere(
                "references",
                column.references?.let {
                    fields {
                        put("table", it.table)
                        putIfThere("module", it.module)
                        putIfThere("entity", it.entity)
                        putIfThere("enforced", it.enforced)
                    }
                },
            )
            putIfThere("declaredReference", column.declaredReference?.let(::tree))
            putIfThere("confirmName", column.confirmName)
            putIfThere(
                "codes",
                column.codes?.map {
                    fields {
                        put("value", it.value)
                        put("name", it.name)
                    }
                },
            )
            putIfThere(
                "timestamp",
                column.timestamp?.let {
                    fields {
                        put("as", it.role)
                        put("confirmed", it.confirmed)
                    }
                },
            )
            putIfThere(
                "required",
                column.required?.let {
                    fields {
                        put("answer", it.answer)
                        put("value", it.value)
                        put("needed", it.needed)
                    }
                },
            )
        }

    // Reading, as .NET reads it: names without regard to case, unknown fields ignored, a missing field as its default.

    private class WrongShape(
        message: String,
    ) : RuntimeException(message)

    @Suppress("TooManyFunctions") // One reader and writer of the whole format, field by field.
    private class Node(
        val json: JsonNode,
        val path: String = "the file",
    ) {
        init {
            if (!json.isObject) throw WrongShape("$path is not an object")
        }

        private fun get(name: String): JsonNode? =
            json
                .properties()
                .lastOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value
                ?.takeUnless { it.isNull }

        private fun wrong(name: String): Nothing = throw WrongShape("\"$name\" of $path has a value of another kind")

        fun textOrNull(name: String): String? = get(name)?.let { if (it.isString) it.asString() else wrong(name) }

        fun text(
            name: String,
            default: String = "",
        ): String = textOrNull(name) ?: default

        fun booleanOrNull(name: String): Boolean? = get(name)?.let { if (it.isBoolean) it.asBoolean() else wrong(name) }

        fun boolean(
            name: String,
            default: Boolean = false,
        ): Boolean = booleanOrNull(name) ?: default

        fun longOrNull(name: String): Long? =
            get(name)?.let {
                when {
                    it.isIntegralNumber && it.canConvertToLong() -> it.asLong()
                    it.isString -> it.asString().toLongOrNull() ?: wrong(name)
                    else -> wrong(name)
                }
            }

        fun long(name: String): Long = longOrNull(name) ?: 0

        fun intOrNull(name: String): Int? = longOrNull(name)?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else wrong(name) }

        fun objectOrNull(name: String): Node? = get(name)?.let { Node(it, "\"$name\"") }

        private fun array(name: String): List<JsonNode>? = get(name)?.let { if (it.isArray) it.values().toList() else wrong(name) }

        fun <T> listOrNull(
            name: String,
            item: (Node) -> T,
        ): MutableList<T>? = array(name)?.mapTo(mutableListOf()) { item(Node(it, "an item of \"$name\"")) }

        fun <T> list(
            name: String,
            item: (Node) -> T,
        ): MutableList<T> = listOrNull(name, item) ?: mutableListOf()

        fun textsOrNull(name: String): List<String>? = array(name)?.map { if (it.isString) it.asString() else wrong(name) }

        fun texts(name: String): List<String> = textsOrNull(name).orEmpty()

        fun textListsOrNull(name: String): List<List<String>>? =
            array(name)?.map { inner ->
                if (!inner.isArray) wrong(name)
                inner.values().map { if (it.isString) it.asString() else wrong(name) }
            }

        /** The members of the object [name], in the order of the file. */
        fun <T> members(
            name: String,
            item: (JsonNode) -> T,
        ): Map<String, T> =
            objectOrNull(name)
                ?.json
                ?.properties()
                ?.associateTo(linkedMapOf()) { it.key to item(it.value) }
                .orEmpty()
    }

    private fun report(root: Node) =
        ImportReport(
            formatVersion = root.intOrNull("formatVersion") ?: ImportReport.CURRENT_FORMAT,
            module = root.text("module"),
            database = root.text("database"),
            serverVersion = root.text("serverVersion"),
            driver = root.textOrNull("driver"),
            schema = root.text("schema"),
            django = root.boolean("django"),
            compatibility =
                root.list("compatibility") {
                    ReportQuestion(it.text("id"), it.text("question"), it.textOrNull("answer"), it.textOrNull("why"))
                },
            entities = root.list("entities", ::entity),
            tables = root.list("tables", ::table),
            space =
                root.objectOrNull("space")?.let { space ->
                    ReportSpace(
                        space.text("note"),
                        space.long("extraBytes"),
                        space.list("tables") {
                            ReportSpaceTable(it.text("table"), it.long("rows"), it.long("bytes"), it.long("extraBytes"))
                        },
                    )
                } ?: ReportSpace(),
            grants = root.texts("grants"),
            risks = root.texts("risks"),
            problems = root.texts("problems"),
            labels = root.objectOrNull("labels")?.let(::labels),
        )

    private fun labels(node: Node): ReportLabels {
        val labels = ReportLabels(node.text("language", ImportLabels.ENGLISH))
        readLabels(node, labels.entities, labels.fields)
        labels.given =
            node.objectOrNull("given")?.let { json ->
                ReportGiven().also { readLabels(json, it.entities, it.fields) }
            }
        return labels
    }

    private fun readLabels(
        node: Node,
        entities: MutableMap<String, ReportEntityLabel>,
        fields: MutableMap<String, String>,
    ) {
        node
            .members("entities") { Node(it, "an entity of \"labels\"") }
            .forEach { (name, said) -> entities[name] = ReportEntityLabel(said.text("one"), said.text("many")) }
        node
            .members("fields") { if (it.isString) it.asString() else throw WrongShape("a label is not a text") }
            .forEach { (name, said) -> fields[name] = said }
    }

    private fun entity(node: Node) =
        ReportEntity(
            name = node.text("name"),
            plural = node.text("plural"),
            root = node.text("root"),
            requiredParts = node.texts("requiredParts"),
            optionalParts =
                node.list("optionalParts") { ReportPart(it.text("table"), it.textOrNull("chosenBy"), it.textOrNull("value")) },
            rootOnly = node.boolean("rootOnly"),
            writing =
                node.objectOrNull("writing")?.let {
                    ReportWriting(
                        it.boolean("enabled"),
                        it.textOrNull("otherApplicationKeepsOtherDataUpToDate"),
                        it.textOrNull("otherApplicationStoppedWriting"),
                    )
                } ?: ReportWriting(),
            delete = node.boolean("delete"),
            displayField = node.textOrNull("displayField"),
            columns = node.textsOrNull("columns"),
            searchBy = node.textsOrNull("searchBy"),
            sortBy = node.textsOrNull("sortBy"),
            filterBy = node.textsOrNull("filterBy"),
            note = node.textOrNull("note"),
        )

    private fun table(node: Node) =
        ReportTable(
            table = node.text("table"),
            decision = node.text("decision", ImportReport.IMPORT),
            reason = node.textOrNull("reason"),
            comment = node.textOrNull("comment"),
            rows = node.long("rows"),
            rowsExact = node.boolean("rowsExact"),
            bytes = node.long("bytes"),
            engine = node.textOrNull("engine"),
            key =
                node.objectOrNull("key")?.let {
                    ReportKey(
                        it.text("column"),
                        it.text("type"),
                        it.text("databaseType"),
                        it.boolean("generated"),
                        it.boolean("fromDefault"),
                        it.objectOrNull("shown")?.let { shown ->
                            ReportShownKey(shown.textOrNull("answer"), shown.text("property", "number"))
                        },
                    )
                },
            adoption =
                node.objectOrNull("adoption")?.let { ReportAdoption(it.text("identifier", "add"), it.text("version", "xmin")) },
            rowsWithoutPart = node.longOrNull("rowsWithoutPart"),
            triggers = node.textsOrNull("triggers"),
            checks = node.textsOrNull("checks"),
            indexed = node.textsOrNull("indexed"),
            unique = node.textListsOrNull("unique"),
            columns = node.list("columns", ::column),
        )

    private fun column(node: Node) =
        ReportColumn(
            column = node.text("column"),
            databaseType = node.text("databaseType"),
            nullable = node.boolean("nullable"),
            default = node.textOrNull("default"),
            use = node.text("use", "field"),
            reason = node.textOrNull("reason"),
            property = node.textOrNull("property"),
            type = node.textOrNull("type"),
            length = node.intOrNull("length"),
            precision = node.intOrNull("precision"),
            scale = node.intOrNull("scale"),
            zone = node.textOrNull("zone"),
            references =
                node.objectOrNull("references")?.let {
                    ReportReference(
                        it.text("table"),
                        it.textOrNull("module"),
                        it.textOrNull("entity"),
                        it.booleanOrNull("enforced"),
                    )
                },
            declaredReference =
                node.objectOrNull("declaredReference")?.let {
                    ReportDeclaredReference(it.text("table"), it.textOrNull("answer"), it.longOrNull("rowsWithoutTarget"))
                },
            confirmName = node.boolean("confirmName"),
            codes = node.listOrNull("codes") { ReportCode(it.text("value"), it.textOrNull("name")) },
            timestamp = node.objectOrNull("timestamp")?.let { ReportTimestamp(it.text("as"), it.booleanOrNull("confirmed")) },
            required =
                node.objectOrNull("required")?.let {
                    ReportRequired(it.textOrNull("answer"), it.textOrNull("value"), it.boolean("needed", default = true))
                },
        )

    private fun description(root: Node) =
        ImportDescription(
            root.members("tables") { json ->
                val table = Node(json, "a table")
                TableDescription(
                    entity = table.textOrNull("entity"),
                    plural = table.textOrNull("plural"),
                    label = table.textOrNull("label"),
                    pluralLabel = table.textOrNull("pluralLabel"),
                    partOf = table.objectOrNull("partOf")?.let { PartDescription(it.textOrNull("chosenBy"), it.textOrNull("value")) },
                    columns =
                        table.members("columns") { inner ->
                            val column = Node(inner, "a column")
                            ColumnDescription(
                                column.textOrNull("property"),
                                column.members("codes") { name ->
                                    if (!name.isString) throw WrongShape("a name of a code is not a text")
                                    name.asString()
                                },
                                column.textOrNull("label"),
                            )
                        },
                )
            },
        )
}
