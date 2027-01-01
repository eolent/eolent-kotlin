package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.ModuleNames
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

/** A property a request may give: [required] to create the part it belongs to. */
internal data class GenField(
    val property: GenProperty,
    val required: Boolean,
) {
    val name: String get() = property.name
    val column: GenColumn get() = property.column
    val part: GenPart get() = property.part

    /** The variable that holds the value of a request. */
    val given: String get() = "given" + ImportModel.pascal(name)
}

/**
 * The write side of an imported entity whose writing is switched on (hub ADR 0018, decisions 13 to 16): create and
 * change, all the tables of a record in one transaction; a change locks the rows of the record, root first, and only
 * then compares the version. Delete is generated only where the report switched it on: the parts first, then the root.
 */
@Suppress(
    "TooManyFunctions",
    "LargeClass",
    "LongMethod",
    "CyclomaticComplexMethod",
    "StringShouldBeRawString",
    "MaxLineLength",
    "LoopWithTooManyJumpStatements",
)
internal class ImportWriteGenerator(
    private val module: GenModule,
    private val names: ModuleNames,
    private val others: Map<String, ModuleNames>,
    private val entity: GenEntity,
) {
    private val fields =
        entity.properties
            .filter { it.column.written == null && it.column.source.use in setOf("field", "reference") }
            .map {
                GenField(
                    it,
                    it.column.source.required
                        ?.answer == "request" ||
                        (!it.column.nullable && !it.column.defaulted),
                )
            }

    private val root = entity.root

    /** The root's columns that choose the optional parts, each with the value of the part. */
    private val choosers: List<Pair<GenPart, Pair<GenColumn, String>>> =
        entity.parts.filter { it.optional }.map { part ->
            val chosen = entity.source.optionalParts.first { it.table == part.table.source.table }
            val column =
                root.columns.firstOrNull { it.source.property == chosen.chosenBy }
                    ?: throw ImportException(
                        "${entity.name}: the part ${chosen.table} is chosen by ${chosen.chosenBy}, which is no property of " +
                            "the table ${root.source.table}",
                    )
            part to (column to literal(column, chosen.value!!))
        }

    private val chooserProperties =
        choosers
            .map { it.second.first }
            .distinct()
            .mapNotNull { column -> entity.properties.firstOrNull { it.column == column && it.part.alias == "r" } }

    /** The tables that another entity of the module hangs on the same root: a row there keeps the root. */
    private val siblings: List<GenTable> =
        module.entities
            .filter { it != entity && it.root == entity.root }
            .flatMap { it.parts.map { part -> part.table } }
            .filter { table -> entity.parts.none { it.table == table } }
            .distinct()

    /** Whether a delete can be refused because the record is also another entity's. */
    val keepsRoot: Boolean get() = entity.deletable && siblings.isNotEmpty()

    /** The interface of the writer, which the application layer holds. */
    fun port(): Pair<List<String>, String> =
        listOf("java.util.UUID") to
            """
            |/** Creates and changes the records; the infrastructure layer implements it, inside the unit of work's transaction. */
            |interface ${entity.name}Writer {
            |    /** The key of the record's root row, or null. */
            |    fun key(id: UUID): ${root.keyType}?
            |
            |    /** Writes a new record into all its tables, or nothing, and answers its identifier. */
            |    fun create(body: Map<String, Any?>): UUID
            |
            |    /**
            |     * Locks the rows of the record, the root first. What the other application commits before is read afterwards,
            |     * what it writes later waits until the transaction ends.
            |     */
            |    fun lock(key: ${root.keyType})
            |
            |    /** Applies a JSON merge patch to the locked record [before]; false when it changes nothing. */
            |    fun update(
            |        key: ${root.keyType},
            |        before: ${entity.name},
            |        body: Map<String, Any?>,
            |    ): Boolean${if (entity.deletable) removal() else ""}
            |}
            """.trimMargin()

    private fun removal(): String =
        "\n\n    /** Removes the locked record from all its tables, the parts before the root. */\n" +
            "    fun delete(key: ${root.keyType})"

    private fun delete(): String {
        val lines = mutableListOf<String>()
        for (table in siblings) {
            lines += "// The record is also another entity's record: removing the root would take that one's with it."
            lines += "if (em.find(${table.rowClass}::class.java, key) != null) {"
            lines += "    throw ModuleException("
            lines += "        ErrorType(ErrorCode.module(\"${module.name}\", \"${entity.name}\", \"PartOfAnother\"), 409),"
            lines += "        \"The record is also a record of another kind.\","
            lines += "    )"
            lines += "}"
        }
        for (part in entity.parts.reversed()) {
            val find = "em.find(${part.table.rowClass}::class.java, key)"
            // One table at a time: each row goes before the one it hangs on.
            if (part.optional) {
                lines += "$find?.let {"
                lines += "    em.remove(it)"
                lines += "    em.flush()"
                lines += "}"
            } else {
                lines += "em.remove($find ?: throw NotFoundException())"
                lines += "em.flush()"
            }
        }
        lines += "em.clear()"
        return "\n\n    override fun delete(key: ${root.keyType}) {\n" + block(lines) + "\n    }"
    }

    // What the writer is made of: its name and type, and what the configuration passes for it.
    private fun dependencies(): List<Triple<String, String, String>> {
        val needed = mutableListOf(Triple("em", "EntityManager", "em"))
        if (usesClock(setOf("timeOfCreate", "timeOfChange"))) needed += Triple("clock", "Clock", "clock")
        if (makesKey()) needed += Triple("ids", "IdGenerator", "ids")
        if (usesTime()) needed += Triple("time", "${module.name}Time", "${module.name}Time(zone)")
        external().forEach { (moduleName, target) ->
            val lookup = lookupName(moduleName, target)
            needed += Triple(lookup, "${target}Lookup", lookup)
        }
        return needed
    }

    /** The parameters of the writer's bean, and the arguments it makes the writer with. */
    fun beanParameters(): Pair<List<String>, List<String>> {
        val needed = dependencies()
        val parameters =
            needed.map { (name, type, _) ->
                if (name == "time") "@Value(\"\\\${${names.kebab}.time-zone:UTC}\") zone: String" else "$name: $type"
            }
        return parameters to needed.map { it.third }
    }

    fun writer(): Pair<List<String>, String> {
        val name = entity.name
        val constructor = dependencies().map { (dependency, type, _) -> "    private val $dependency: $type," }
        val imports =
            external()
                .map { (moduleName, target) -> "${others.getValue(moduleName).pkg}.contracts.${target}Lookup" }
                .toMutableList()
        val body =
            """
            |/**
            | * Writes the records, all the tables of one in one transaction (hub ADR 0018, decision 13). The values the
            | * application writes on its own are those the report answered for the required columns. A unique index of the
            | * database refuses with `409 ${module.name}.$name.Duplicate`; a rule of the other application that the module
            | * does not know refuses with `409 Eolent.RefusedByDatabase`, and either way nothing is written.${if (entity.deletable) "" else " Nothing is deleted."}
            | */
            |class Jpa${name}Writer(
            |${constructor.joinToString("\n")}
            |) : ${name}Writer {
            |    override fun key(id: UUID): ${root.keyType}? =
            |        em
            |            .createQuery("select r.key from ${root.rowClass} r where r.${root.identifierMember} = :id", ${javaType(
                root.keyType,
            )})
            |            .setParameter("id", id)
            |            .resultList
            |            .singleOrNull()
            |
            |${create()}
            |
            |    override fun lock(key: ${root.keyType}) {
            |        ImportedRows.lock(
            |            em,
            |            listOf(
            |${entity.parts.joinToString("\n") { "                ImportedRow(${it.table.rowClass}::class.java, key)," }}
            |            ),
            |        )
            |    }
            |
            |${update()}${if (entity.deletable) delete() else ""}
            |${references()}}
            """.trimMargin()
        imports +=
            listOf(
                "com.eolentislabs.eolent.data.ImportedRow",
                "com.eolentislabs.eolent.data.ImportedRows",
                "com.eolentislabs.eolent.kernel.errors.NotFoundException",
                "com.eolentislabs.eolent.kernel.errors.PlatformErrors",
                "com.eolentislabs.eolent.kernel.errors.ProblemLocation",
                "com.eolentislabs.eolent.kernel.errors.ValidationException",
                "com.eolentislabs.eolent.kernel.ids.IdGenerator",
                "${names.pkg}.application.Fields",
                "${names.pkg}.application.$name",
                "${names.pkg}.application.${name}Writer",
                "${names.pkg}.infrastructure.${module.name}Time",
                "jakarta.persistence.EntityManager",
                "org.hibernate.engine.spi.SessionImplementor",
                "java.math.BigDecimal",
                "java.time.Clock",
                "java.time.Instant",
                "java.time.LocalDate",
                "java.time.LocalDateTime",
                "java.time.ZoneOffset",
                "java.time.temporal.ChronoUnit",
                "java.util.UUID",
            ) + fields.filter { coded(it.column) }.map { "${names.pkg}.application.${codesObject(it.property)}" }
        if (keepsRoot) {
            imports +=
                listOf("ErrorCode", "ErrorType", "ModuleException").map { "com.eolentislabs.eolent.kernel.errors.$it" }
        }
        return imports to body
    }

    private fun create(): String {
        val lines = mutableListOf<String>()
        if (usesClock(setOf("timeOfCreate", "timeOfChange"))) lines += "val now = clock.instant().truncatedTo(ChronoUnit.MICROS)"
        // The root and the required parts first: a property they lack is said before anything is written.
        fields.forEach { field ->
            val read = read(field)
            lines +=
                "val ${field.given} = " +
                if (field.required && !field.part.optional) "Fields.required($read, \"${field.name}\")" else read
        }
        for (part in entity.parts) {
            val row = part.alias
            val own = fields.filter { it.part == part }
            val body = mutableListOf("val $row = ${part.table.rowClass}()")
            if (part.alias != "r") {
                body += "$row.key = r.key"
            } else if (makesKey()) {
                body += "$row.key = ids.next()"
            }
            body += writtenBy(part, setOf("fixed", "timeOfCreate", "timeOfChange"))
            own.forEach { field -> body += assign(row, field) }
            body += "em.persist($row)"
            // One table at a time: the database orders nothing, and each row needs the one above it.
            body += "em.flush()"
            if (!part.optional) {
                lines += body
                continue
            }
            val condition = chosen("r", part)
            lines += "if ($condition) {"
            lines += body.map { "    $it" }
            // A property of a part that the value does not choose has nowhere to go.
            if (own.isNotEmpty()) {
                lines += "} else {"
                own.forEach { lines += "    if (${it.given} != null) Fields.invalid(\"${it.name}\")" }
            }
            lines += "}"
        }
        lines += if (root.identifierIsKey) "val id = r.key" else "val id = checkNotNull(r.id)"
        lines += "// What the database gave the rows is read anew."
        lines += "em.clear()"
        lines += "return id"
        return "    override fun create(body: Map<String, Any?>): UUID {\n" + block(lines) + "\n    }"
    }

    private fun update(): String {
        val lines = mutableListOf<String>()
        // The value that chooses a part cannot be changed; the one the record has is accepted.
        chooserProperties.forEach {
            lines += "if (\"${it.name}\" in body && body[\"${it.name}\"] != before.${backtick(it.name)}) Fields.invalid(\"${it.name}\")"
        }
        val changeable = fields.filter { field -> field.property !in chooserProperties }
        // Every value is read and every reference looked up before the first row changes: a query would write it early.
        changeable.forEach { field ->
            val changes = "changes" + ImportModel.pascal(field.name)
            // What the record shows now is accepted as it is: a stored code without a name, a record that is gone.
            val differs =
                when {
                    field.column.source.use == "reference" -> " && Fields.uuid(body, \"${field.name}\") != before.${backtick(field.name)}"
                    field.column.source.codes != null -> " && ${text(field)} != before.${backtick(field.name)}"
                    else -> ""
                }
            lines += "val $changes = \"${field.name}\" in body$differs"
            lines += "val ${field.given} = if ($changes) ${read(field)} else null"
        }
        for (part in entity.parts) {
            val row = part.alias
            val own = changeable.filter { it.part == part }
            val versioned = own.isNotEmpty() || part.alias == "r" || part.table.columns.any { it.written == "timeOfChange" }
            if (!versioned) continue
            val find = "em.find(${part.table.rowClass}::class.java, key)"
            if (!part.optional) {
                lines += "val $row = $find ?: throw NotFoundException()"
                own.forEach { lines += change(row, it) }
                continue
            }
            lines += "var $row: ${part.table.rowClass}? = $find"
            if (own.isEmpty()) continue
            val any = own.joinToString(" || ") { "${it.given} != null" }
            lines += "if (!(${chosen("r", part)})) {"
            own.forEach { lines += "    if (${it.given} != null) Fields.invalid(\"${it.name}\")" }
            lines += "} else if ($row != null || $any) {"
            // The other application may have left the chosen part out: giving one of its properties makes the row.
            lines += "    if ($row == null) {"
            own.filter { it.required }.forEach {
                lines += "        if (\"${it.name}\" !in body) Fields.required<Any>(null, \"${it.name}\")"
            }
            lines += "        val made = ${part.table.rowClass}()"
            lines += "        made.key = key"
            writtenBy(part, setOf("fixed", "timeOfCreate", "timeOfChange"), "made").forEach { lines += "        $it" }
            own.forEach { lines += assign("made", it, present = true).map { line -> "        $line" } }
            lines += "        em.persist(made)"
            lines += "        $row = made"
            lines += "    } else {"
            own.forEach { lines += change(row, it).map { line -> "        $line" } }
            lines += "    }"
            lines += "}"
        }
        lines += "// A request that changes nothing writes nothing."
        lines += "if (!em.unwrap(SessionImplementor::class.java).isDirty) return false"
        val times = mutableListOf<String>()
        entity.parts.forEach { part ->
            part.table.columns.filter { it.written == "timeOfChange" }.forEach {
                val set = "${backtick(it.member)} = ${now(it)}"
                times += if (part.optional) "${part.alias}?.let { row -> row.$set }" else "${part.alias}.$set"
            }
        }
        if (times.isNotEmpty()) {
            lines += "val now = clock.instant().truncatedTo(ChronoUnit.MICROS)"
            lines += times
        }
        lines += "em.flush()"
        lines += "em.clear()"
        lines += "return true"
        val signature =
            "    override fun update(\n        key: ${root.keyType},\n        before: ${entity.name},\n" +
                "        body: Map<String, Any?>,\n    ): Boolean {\n"
        return signature + block(lines) + "\n    }"
    }

    private fun block(lines: List<String>): String = lines.joinToString("\n") { "        $it" }

    private fun chosen(
        row: String,
        part: GenPart,
    ): String {
        val (column, value) = choosers.first { it.first == part }.second
        return "$row.${backtick(column.member)} == $value"
    }

    // The statements that give a new row the value of a request. With [present], only a value that was sent is set.
    private fun assign(
        row: String,
        field: GenField,
        present: Boolean = false,
    ): List<String> {
        val member = "$row.${backtick(field.column.member)}"
        // What a required part of the record needs was checked when it was read.
        val value = if (field.required && field.part.optional) "Fields.required(${field.given}, \"${field.name}\")" else field.given
        return listOf(if (present && field.column.optionalInRow) "if (${field.given} != null) $member = $value" else "$member = $value")
    }

    // The statement that changes a row: null clears a column that may be empty, else the property is required.
    private fun change(
        row: String,
        field: GenField,
    ): List<String> {
        val changes = "changes" + ImportModel.pascal(field.name)
        val clears =
            field.column.nullable && field.column.source.required
                ?.answer != "request"
        val value = if (clears) field.given else "Fields.required(${field.given}, \"${field.name}\")"
        return listOf("if ($changes) $row.${backtick(field.column.member)} = $value")
    }

    private fun writtenBy(
        part: GenPart,
        kinds: Set<String>,
        row: String = part.alias,
    ): List<String> =
        part.table.columns.filter { it.written in kinds }.map {
            val value =
                if (it.written == "fixed") {
                    literal(it, it.source.required!!.value!!)
                } else {
                    now(it)
                }
            "$row.${backtick(it.member)} = $value"
        }

    private fun now(column: GenColumn): String =
        when (column.type) {
            "Instant" -> {
                "now"
            }

            "LocalDateTime" -> {
                "time.local(now)"
            }

            "LocalDate" -> {
                "LocalDate.ofInstant(now, ZoneOffset.UTC)"
            }

            else -> {
                throw ImportException(
                    "the column ${column.source.column} (${column.source.databaseType}) cannot hold the time of a write",
                )
            }
        }

    // The value of a request as text, for a comparison with what the record shows.
    private fun text(field: GenField): String = "Fields.text(body, \"${field.name}\", Int.MAX_VALUE)"

    // The expression that reads a property of a request as the row holds it; null for one that is missing or null.
    private fun read(field: GenField): String {
        val column = field.column
        val source = column.source
        val name = "\"${field.name}\""
        if (source.use == "reference") return "Fields.uuid(body, $name)?.let { ${keyOf(field)} ?: unknown($name) }"
        if (source.codes != null) {
            val code = "(${codesObject(field.property)}.code(it) ?: Fields.invalid($name))"
            val converted =
                when (column.type) {
                    "Int" -> "$code.toInt()"
                    "Long" -> "$code.toLong()"
                    "Boolean" -> "$code.let { code -> code == \"1\" || code == \"true\" }"
                    "BigDecimal" -> "BigDecimal($code)"
                    "UUID" -> "UUID.fromString($code)"
                    else -> code
                }
            return "${text(field)}?.let { $converted }"
        }
        return when (column.type) {
            "String" -> "Fields.text(body, $name, ${source.length ?: "Int.MAX_VALUE"})"
            "Int" -> ranged("Fields.int(body, $name)", name, range(source.databaseType))
            "Long" -> ranged("Fields.long(body, $name)", name, range(source.databaseType))
            "BigDecimal" -> "Fields.decimal(body, $name, ${source.precision ?: UNBOUNDED_PRECISION}, ${source.scale ?: UNBOUNDED_SCALE})"
            "Boolean" -> "Fields.bool(body, $name)"
            "LocalDate" -> "Fields.date(body, $name)"
            "LocalDateTime" -> "Fields.instant(body, $name)?.let(time::local)"
            "Instant" -> "Fields.instant(body, $name)"
            else -> "Fields.uuid(body, $name)"
        }
    }

    private fun ranged(
        read: String,
        name: String,
        range: String?,
    ): String = if (range == null) read else "$read?.also { if (it !in $range) Fields.invalid($name) }"

    // The values a column of a smaller or an unsigned type takes, where the type of the row holds more.
    private fun range(databaseType: String): String? {
        val type = databaseType.substringBefore('(').substringBefore(' ')
        val unsigned = databaseType.endsWith("unsigned")
        return when (type) {
            "tinyint" -> if (unsigned) "0..255" else "-128..127"
            "smallint", "int2" -> if (unsigned) "0..65535" else "-32768..32767"
            "mediumint" -> if (unsigned) "0..16777215" else "-8388608..8388607"
            "int" -> "0L..4294967295L".takeIf { unsigned }
            "bigint" -> "0L..Long.MAX_VALUE".takeIf { unsigned }
            else -> null
        }
    }

    // The key that the identifier of a reference stands for.
    private fun keyOf(field: GenField): String {
        val reference = entity.references.first { it.property == field.property }
        val external = reference.module ?: return "keyOf${reference.entity}${ImportModel.pascal(field.name)}(it)"
        val found = "${lookupName(external, reference.entity)}.keysOfIds(listOf(it))[it]"
        // A column of another module may be narrower than the lookup's `Long`: a key that does not fit names no record.
        return if (field.column.type == "Int") "$found?.takeIf { key -> key.toInt().toLong() == key }?.toInt()" else found
    }

    private fun references(): String {
        val internal = entity.references.filter { it.target != null && fields.any { field -> field.property == it.property } }
        val functions =
            internal.joinToString("") {
                val target = it.target!!
                val name = "keyOf${it.entity}${ImportModel.pascal(it.property.name)}"
                "\n    private fun $name(id: UUID): ${target.keyType}? =\n" +
                    "        em\n" +
                    "            .createQuery(\"select r.key from ${target.rowClass} r where r.${target.identifierMember} = :id\", " +
                    "${javaType(target.keyType)})\n" +
                    "            .setParameter(\"id\", id)\n" +
                    "            .resultList\n" +
                    "            .singleOrNull()\n"
            }
        if (fields.none { it.column.source.use == "reference" }) return functions
        return functions +
            "\n    private fun unknown(name: String): Nothing =\n" +
            "        throw ValidationException.of(PlatformErrors.Items.UNKNOWN_VALUE, ProblemLocation.Pointer(\"/\$name\"))\n"
    }

    /** What the use cases of a written entity add to the reading ones. */
    fun useCases(): String =
        """
        |
        |    /** Writes a new record into all its tables, with one audit entry, or nothing. */
        |    fun create(body: Map<String, Any?>): ${entity.name} =
        |        unique {
        |            unitOfWork.run { outbox ->
        |                val id = writer.create(body)
        |                val created = checkNotNull(store.find(id)) { "The record that was just written is not there." }
        |                audit.recordChange(outbox, MODULE, ENTITY, AuditKind.CREATE, id.toString(), AuditChanges.between(null, shown(created)))
        |                created
        |            }
        |        }
        |
        |    /**
        |     * Applies a JSON merge patch while the rows of the record are locked; [ifMatch] checks the version the caller
        |     * read before anything changes.
        |     */
        |    fun update(
        |        id: String,
        |        patch: Map<String, Any?>,
        |        ifMatch: (${entity.name}) -> Unit,
        |    ): ${entity.name} {
        |        val identifier = runCatching { UUID.fromString(id) }.getOrNull() ?: throw NotFoundException()
        |        // The key is looked up in a transaction of its own: on MySQL a plain read starts the snapshot that the
        |        // later plain reads see, and it must not start before the rows are locked.
        |        val key = unitOfWork.run { writer.key(identifier) } ?: throw NotFoundException()
        |        return unique {
        |            unitOfWork.run { outbox ->
        |                writer.lock(key)
        |                val before = store.find(identifier) ?: throw NotFoundException()
        |                ifMatch(before)
        |                if (!writer.update(key, before, patch)) return@run before
        |                val after = checkNotNull(store.find(identifier)) { "The record that was just written is not there." }
        |                val changes = AuditChanges.between(shown(before), shown(after))
        |                audit.recordChange(outbox, MODULE, ENTITY, AuditKind.UPDATE, identifier.toString(), changes)
        |                after
        |            }
        |        }
        |    }
        |
        |${if (entity.deletable) deleteUseCase() else ""}    private fun <T> unique(work: () -> T): T =
        |        try {
        |            work()
        |        } catch (violation: UniqueViolationException) {
        |            throw ModuleException(DUPLICATE, "A unique index of the database already holds one of the values.")
        |        }
        |
        |    // The change set of an audit entry: what the API shows, less the version.
        |    private fun shown(record: ${entity.name}): ObjectNode = json.valueToTree<ObjectNode>(record).also { it.remove("version") }
        |
        |    private companion object {
        |        const val MODULE = "${names.kebab}"
        |        const val ENTITY = "${entity.name}"
        |        val DUPLICATE = ErrorType(ErrorCode.module("${module.name}", "${entity.name}", "Duplicate"), 409)
        |    }
        |
        """.trimMargin()

    private fun deleteUseCase(): String =
        """
        |    /** Removes a record from all its tables while its rows are locked, with one audit entry. */
        |    fun delete(
        |        id: String,
        |        ifMatch: (${entity.name}) -> Unit,
        |    ) {
        |        val identifier = runCatching { UUID.fromString(id) }.getOrNull() ?: throw NotFoundException()
        |        val key = unitOfWork.run { writer.key(identifier) } ?: throw NotFoundException()
        |        unitOfWork.run { outbox ->
        |            writer.lock(key)
        |            val before = store.find(identifier) ?: throw NotFoundException()
        |            ifMatch(before)
        |            writer.delete(key)
        |            val changes = AuditChanges.between(shown(before), null)
        |            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.DELETE, identifier.toString(), changes)
        |        }
        |    }
        |
        |
        """.trimMargin()

    /** The handlers of the controller that create and change. */
    fun handlers(
        path: String,
        id: String,
        operation: String,
    ): String {
        val versioned = entity.versioned
        val tag = if (versioned) "\n        Versions.setETag(response, created.version)" else ""
        val changedTag = if (versioned) "\n        Versions.setETag(response, changed.version)" else ""
        val ifMatch = if (versioned) ", ifMatch = true" else ""
        val request = if (versioned) "\n        request: HttpServletRequest," else ""
        val check = if (versioned) "{ current -> Versions.requireIfMatch(request, current.version) }" else "{ }"
        return """
            |
            |    @PostMapping("$path")
            |    @EolentOperation("${operation}Create", idempotent = true)
            |    fun create(
            |        @RequestBody body: Map<String, Any?>,
            |        response: HttpServletResponse,
            |    ): ${entity.name} {
            |        val created = records.create(body)
            |        response.status = HttpServletResponse.SC_CREATED
            |        response.setHeader("Location", "$path/${'$'}{created.id}")$tag
            |        return created
            |    }
            |
            |    @PatchMapping("$path/{$id}", consumes = ["application/merge-patch+json"])
            |    @EolentOperation("${operation}Update"$ifMatch)
            |    fun update(
            |        @PathVariable $id: String,
            |        @RequestBody patch: Map<String, Any?>,$request
            |        response: HttpServletResponse,
            |    ): ${entity.name} {
            |        val changed = records.update($id, patch) $check$changedTag
            |        return changed
            |    }
            |${if (entity.deletable) deleteHandler(path, id, operation) else ""}
            """.trimMargin()
    }

    private fun deleteHandler(
        path: String,
        id: String,
        operation: String,
    ): String {
        val versioned = entity.versioned
        val ifMatch = if (versioned) ", ifMatch = true" else ""
        val request = if (versioned) "\n        request: HttpServletRequest," else ""
        val check = if (versioned) "{ current -> Versions.requireIfMatch(request, current.version) }" else "{ }"
        return """
            |
            |    @DeleteMapping("$path/{$id}")
            |    @EolentOperation("${operation}Delete"$ifMatch)
            |    fun delete(
            |        @PathVariable $id: String,$request
            |        response: HttpServletResponse,
            |    ) {
            |        records.delete($id) $check
            |        response.status = HttpServletResponse.SC_NO_CONTENT
            |    }
            |
            """.trimMargin()
    }

    private fun usesClock(kinds: Set<String>): Boolean = entity.parts.any { part -> part.table.columns.any { it.written in kinds } }

    private fun makesKey(): Boolean = root.source.key?.type == "guid"

    private fun usesTime(): Boolean =
        entity.parts.any { part -> part.table.columns.any { it.type == "LocalDateTime" && it.written?.startsWith("time") == true } } ||
            fields.any { it.column.type == "LocalDateTime" }

    private fun external(): List<Pair<String, String>> =
        entity.references
            .filter { it.module != null && fields.any { field -> field.property == it.property } }
            .map { it.module!! to it.entity }
            .distinct()

    private fun lookupName(
        moduleName: String,
        target: String,
    ): String = moduleName.replaceFirstChar { it.lowercase() } + target

    private fun coded(column: GenColumn): Boolean = column.source.use != "reference" && column.source.codes != null

    private fun codesObject(property: GenProperty): String = entity.name + ImportModel.pascal(property.name) + "Codes"

    private fun backtick(name: String): String = ImportGenerator.backtick(name)

    private fun javaType(type: String): String = "$type::class.javaObjectType"

    // A value of the report as the Kotlin literal of the column's type, checked now so that the module compiles.
    private fun literal(
        column: GenColumn,
        value: String,
    ): String {
        fun checked(test: (String) -> Any): String {
            if (runCatching { test(value) }.isFailure) {
                throw ImportException("\"$value\" is not a value of the column ${column.source.column} (${column.source.databaseType})")
            }
            return value
        }
        val text = ImportGenerator.literal(value)
        return when (column.type) {
            "String" -> {
                text
            }

            "Int" -> {
                checked { it.toInt() }
            }

            "Long" -> {
                checked { it.toLong() } + "L"
            }

            "BigDecimal" -> {
                checked { BigDecimal(it) }
                "BigDecimal($text)"
            }

            "Boolean" -> {
                when (value.lowercase()) {
                    "true", "1", "yes" -> "true"
                    "false", "0", "no" -> "false"
                    else -> throw ImportException("\"$value\" is not true or false (${column.source.column})")
                }
            }

            "UUID" -> {
                checked { UUID.fromString(it) }
                "UUID.fromString($text)"
            }

            "LocalDate" -> {
                checked { LocalDate.parse(it) }
                "LocalDate.parse($text)"
            }

            "LocalDateTime" -> {
                checked { LocalDateTime.parse(it) }
                "LocalDateTime.parse($text)"
            }

            "Instant" -> {
                checked { Instant.parse(it) }
                "Instant.parse($text)"
            }

            else -> {
                throw ImportException("the column ${column.source.column} (${column.source.databaseType}) takes no fixed value")
            }
        }
    }

    private companion object {
        /** For a number whose column sets no limit. */
        const val UNBOUNDED_PRECISION = 2000
        const val UNBOUNDED_SCALE = 1000
    }
}
