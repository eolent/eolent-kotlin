package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.ApiNames

/**
 * The test of the writers of an imported module, on a real database whose tables are those of [ImportTestGenerator]: what
 * goes wrong when the other application writes the same tables (it changes, removes or adds a row of the record, or holds
 * one in a transaction, between the read and the write) and when an insert into a further table fails. The cases are those
 * of eolent-dotnet's generated `WriteTests`.
 */
@Suppress("TooManyFunctions", "LongMethod", "StringShouldBeRawString", "MaxLineLength")
internal class ImportWriteTestGenerator(
    private val module: GenModule,
    private val others: List<GenModule>,
    private val tables: ImportTestGenerator,
) {
    private val mysql = module.report.database == DbKind.MYSQL.provider

    /** A property a request gives, with what the generated test sends for it. */
    private class Sent(
        val property: GenProperty,
        val value: String,
    )

    /** One entity's tests: what a new record of it is, and the rows the other application would touch. */
    private inner class Writing(
        val entity: GenEntity,
    ) {
        val name = entity.name
        val path = "/api/v1/${ApiNames.apiPath(entity.plural)}"
        val root = entity.root

        /** The optional part that the records of the tests have: the first. */
        val optional = entity.parts.firstOrNull { it.optional }

        val parts = entity.parts.filter { !it.optional || it == optional }

        private val chosen = optional?.let { part -> entity.source.optionalParts.first { it.table == part.table.source.table } }

        val chooser: GenProperty? =
            chosen?.let { part -> entity.properties.firstOrNull { it.part.alias == "r" && it.column.source.property == part.chosenBy } }

        val given: List<GenProperty> =
            entity.properties.filter {
                it.column.written == null && it.column.source.use in setOf("field", "reference") &&
                    (!it.part.optional || it.part == optional)
            }

        fun sent(property: GenProperty): Sent {
            val source = property.column.source
            val value =
                when {
                    source.use == "reference" -> {
                        "first(\"${referred(property)}\")"
                    }

                    property == chooser -> {
                        val code = source.codes?.firstOrNull { it.value == chosen!!.value }
                        literalOf(property, code?.name ?: chosen!!.value!!)
                    }

                    else -> {
                        sample(property, 1)
                    }
                }
            return Sent(property, value)
        }

        // The list of the records a reference names, in this module or in an earlier one.
        private fun referred(property: GenProperty): String {
            val reference = entity.references.first { it.property == property }
            val holder = reference.module?.let { other -> others.first { it.name == other } } ?: module
            return "/api/v1/${ApiNames.apiPath(holder.entities.first { it.name == reference.entity }.plural)}"
        }

        /** The property that a change of the tests sets, with its new value. */
        val changed: Sent? =
            given
                .firstOrNull {
                    it != chooser && !it.part.optional && it.column.source.use == "field" && it.column.source.codes == null &&
                        it.type in setOf("String", "Int", "Long", "BigDecimal")
                }?.let { Sent(it, sample(it, 2)) }

        /** References that the database does not hold: only the application keeps a request from naming a record that is not there. */
        val unheld: List<GenProperty> =
            given.filter {
                it != chooser && it.column.source.use == "reference" && it.column.source.references
                    ?.enforced != true
            }

        fun tableName(part: GenPart): String = tables.tableName(entity.schema, part.table)

        /** The statement, up to the key, that selects the record's row of a part. */
        fun where(part: GenPart): String = " WHERE ${tables.quote(part.table.keyColumn)} = "

        fun update(part: GenPart): String = "UPDATE ${tableName(part)} SET ${tables.touch(part.table)}${where(part)}"
    }

    fun file(): GenFile {
        val name = "${module.name}WriteTest"
        val tests = module.entities.filter { it.writable }.joinToString("") { tests(Writing(it)) }
        val doc =
            """
            |/**
            | * The writers of the ${module.name} module over HTTP, on a real database, beside another application that writes the
            | * same tables: here it is the test, which knows nothing of versions.
            | */
            """.trimMargin()
        val text = tables.testClass(name, doc, helpers() + tests)
        val more =
            listOf(
                "org.springframework.http.HttpMethod",
                "org.springframework.http.MediaType",
                "java.util.concurrent.CompletableFuture",
                "java.util.concurrent.TimeUnit",
                "kotlin.test.assertNotEquals",
                "kotlin.test.assertFalse",
                "org.springframework.test.web.servlet.client.RestTestClient",
            )
        val used =
            more.filter { it.startsWith("kotlin.test.") || it.substringAfterLast('.') in text }
        return tables.source(name, text, used)
    }

    private fun helpers(): String =
        """
        |
        |        private class Answer(
        |            val status: Int,
        |            val body: Map<*, *>,
        |            val tag: String?,
        |        )
        |
        |        private fun send(
        |            method: HttpMethod,
        |            path: String,
        |            body: Map<String, Any?>? = null,
        |            ifMatch: String? = null,
        |        ): Answer {
        |            val request = client.method(method).uri(path).header("Authorization", "Bearer ${'$'}token")
        |            ifMatch?.let { request.header("If-Match", it) }
        |            if (body != null) {
        |                val type = if (method == HttpMethod.PATCH) "application/merge-patch+json" else "application/json"
        |                request.contentType(MediaType.parseMediaType(type)).body(body)
        |            }
        |            val answer = request.exchange().returnResult(Map::class.java)
        |            return Answer(answer.status.value(), answer.responseBody.orEmpty(), answer.responseHeaders.eTag)
        |        }
        |
        |        private fun read(id: Any?, list: String): Answer = send(HttpMethod.GET, "${'$'}list/${'$'}id")
        |
        |        /** The identifier of a record that is there, for a reference. */
        |        private fun first(list: String): Any? {
        |            val items = send(HttpMethod.GET, "${'$'}list?limit=1").body["items"] as List<*>
        |            return (items.first() as Map<*, *>)["id"]
        |        }
        |
        |        private fun value(query: String): String =
        |            connect().use { connection ->
        |                connection.createStatement().use { statement ->
        |                    statement.executeQuery(query).use {
        |                        check(it.next()) { "no row: ${'$'}query" }
        |                        it.getString(1)
        |                    }
        |                }
        |            }
        |
        """.trimMargin()

    private fun tests(one: Writing): String {
        val cases = mutableListOf(record(one), created(one))
        if (one.entity.versioned) {
            cases += oldVersion(one)
            cases += uncommitted(one)
        }
        one.entity.parts
            .drop(1)
            .firstOrNull { !it.optional }
            ?.let { cases += removedRequired(one, it) }
        if (one.entity.versioned) one.optional?.let { cases += removedOrAdded(one, it) }
        one.unheld.forEach { cases += missing(one, it) + gone(one, it) }
        one.parts.getOrNull(1)?.let { cases += failedInsert(one, it) }
        if (one.entity.deletable) cases += deleted(one)
        return cases.joinToString("")
    }

    // What a test makes a record with, the record's key in the database, and the version it shows.
    private fun record(one: Writing): String {
        val name = one.name
        val values =
            one.given.joinToString("\n") {
                "                    ${ImportGenerator.literal(it.name)} to ${one.sent(it).value},"
            }
        val identifier = tables.quote(if (one.root.identifierIsKey) one.root.keyColumn else "eolent_id")
        val select =
            "SELECT ${tables.quote(one.root.keyColumn)} FROM ${tables.tableName(one.entity.schema, one.root)} WHERE $identifier = "
        // A UUID key is the identifier of the API.
        val id = if (mysql) "\"UUID_TO_BIN('\$id')\"" else "\"'\$id'\""
        val key = if (one.root.keyType == "UUID") id else "value(${ImportGenerator.literal(select)} + $id)"
        return """
            |
            |        private fun values$name(): Map<String, Any?> =
            |            mapOf(
            |$values
            |            )
            |
            |        private fun create$name(body: Map<String, Any?> = values$name()): Answer = send(HttpMethod.POST, "${one.path}", body)
            |
            |        /** The key of the record's rows, as a statement writes it. */
            |        private fun key$name(id: Any?): String = $key
            |
            |        private fun change$name(
            |            id: Any?,
            |            version: String?,
            |        ): Answer = send(HttpMethod.PATCH, "${one.path}/${'$'}id", ${change(one)}, version)
            |
            |        /** A new record, and its identifier and version. */
            |        private fun made$name(): Pair<Any?, String?> {
            |            val made = create$name()
            |            assertEquals(201, made.status, made.body.toString())
            |            return made.body["id"] to read(made.body["id"], "${one.path}").tag
            |        }
            |
            """.trimMargin()
    }

    private fun change(one: Writing): String =
        one.changed?.let { "mapOf(${ImportGenerator.literal(it.property.name)} to ${it.value})" } ?: "emptyMap()"

    private fun created(one: Writing): String {
        val name = one.name
        val shows =
            one.changed?.let {
                val read = "changed.body[\"${it.property.name}\"]"
                if (it.property.type == "String") {
                    "\n            assertEquals(${it.value}, $read)"
                } else {
                    // The answer writes a number with the scale of its column.
                    "\n            assertEquals(${it.value}.0, $read.toString().toDouble())"
                }
            }
        return """
            |
            |        @Test
            |        fun `$name is created and changed as one record`() {
            |            val (id, version) = made$name()
            |            val changed = change$name(id, version)
            |            assertEquals(200, changed.status, changed.body.toString())
            |            assertEquals(id, changed.body["id"])${shows.orEmpty()}
            |        }
            |
            """.trimMargin()
    }

    private fun oldVersion(one: Writing): String {
        val name = one.name
        val changes = one.parts.joinToString("\n") { "                    ${ImportGenerator.literal(one.update(it))}," }
        return """
            |
            |        @Test
            |        fun `$name refuses a version that the other application made old and writes nothing`() {
            |            val changes =
            |                listOf(
            |$changes
            |                )
            |            for (statement in changes) {
            |                val (id, version) = made$name()
            |                execute(statement + key$name(id))
            |                val now = read(id, "${one.path}").tag
            |                assertNotEquals(version, now)
            |                assertEquals(412, change$name(id, version).status)
            |                assertEquals(now, read(id, "${one.path}").tag)
            |            }
            |        }
            |
            """.trimMargin()
    }

    private fun uncommitted(one: Writing): String {
        val name = one.name
        return """
            |
            |        @Test
            |        fun `$name waits for a change that the other application has not committed and then refuses`() {
            |            val (id, version) = made$name()
            |            connect().use { shop ->
            |                shop.autoCommit = false
            |                shop.createStatement().use { it.execute(${ImportGenerator.literal(
            one.update(one.parts.last()),
        )} + key$name(id)) }
            |                val change = CompletableFuture.supplyAsync { change$name(id, version).status }
            |                Thread.sleep(1000)
            |                assertFalse(change.isDone)
            |                shop.commit()
            |                assertEquals(412, change.get(30, TimeUnit.SECONDS))
            |            }
            |        }
            |
            """.trimMargin()
    }

    private fun removedRequired(
        one: Writing,
        part: GenPart,
    ): String {
        val name = one.name
        val delete = "DELETE FROM ${one.tableName(part)}${one.where(part)}"
        return """
            |
            |        @Test
            |        fun `$name is not found when the other application removed a required part`() {
            |            val (id, _) = made$name()
            |            execute(${ImportGenerator.literal(delete)} + key$name(id))
            |            assertEquals(404, change$name(id, "*").status)
            |        }
            |
            """.trimMargin()
    }

    private fun removedOrAdded(
        one: Writing,
        part: GenPart,
    ): String {
        val name = one.name
        val columns = part.table.columns
        val names = (listOf(part.table.keyColumn) + columns.map { it.source.column }).joinToString { tables.quote(it) }
        val values = columns.joinToString("") { ", " + tables.value(it.source, 1) }
        val delete = "DELETE FROM ${one.tableName(part)}${one.where(part)}"
        val insert = "INSERT INTO ${one.tableName(part)} ($names) VALUES ("
        return """
            |
            |        @Test
            |        fun `$name refuses a version from before the other application removed or added a part`() {
            |            val (id, version) = made$name()
            |            val key = key$name(id)
            |            execute(${ImportGenerator.literal(delete)} + key)
            |            assertEquals(412, change$name(id, version).status)
            |            val without = read(id, "${one.path}").tag
            |            execute(${ImportGenerator.literal(insert)} + key + ${ImportGenerator.literal("$values)")})
            |            assertEquals(412, change$name(id, without).status)
            |        }
            |
            """.trimMargin()
    }

    // The value of no record that a reference holds, far from the rows the tests make.
    private fun nowhere(property: GenProperty): String {
        val column = property.column.source
        return tables.value(column, if (column.databaseType.startsWith("tinyint")) FAR_IN_A_BYTE else FAR)
    }

    private fun missing(
        one: Writing,
        property: GenProperty,
    ): String {
        val name = one.name
        val count = "SELECT COUNT(*) FROM ${tables.tableName(one.entity.schema, one.root)}"
        val wire = ImportGenerator.literal(property.name)
        return """
            |
            |        @Test
            |        fun `$name is not saved with a ${property.name} that names no record`() {
            |            val before = value(${ImportGenerator.literal(count)})
            |            assertEquals(400, create$name(values$name() + ($wire to UUID.randomUUID())).status)
            |            assertEquals(before, value(${ImportGenerator.literal(count)}))
            |            val (id, _) = made$name()
            |            val held = read(id, "${one.path}").body[$wire]
            |            val changed = send(HttpMethod.PATCH, "${one.path}/${'$'}id", mapOf($wire to UUID.randomUUID()), "*")
            |            assertEquals(400, changed.status)
            |            assertEquals(held, read(id, "${one.path}").body[$wire])
            |        }
            |
            """.trimMargin()
    }

    private fun gone(
        one: Writing,
        property: GenProperty,
    ): String {
        val name = one.name
        val part = property.part
        val column = tables.quote(property.column.source.column)
        val set = "UPDATE ${one.tableName(part)} SET $column = ${nowhere(property)}${one.where(part)}"
        val held = "SELECT COUNT(*) FROM ${one.tableName(part)} WHERE $column = ${nowhere(property)}"
        val wire = ImportGenerator.literal(property.name)
        return """
            |
            |        @Test
            |        fun `$name is saved though ${property.name} names a record that is gone`() {
            |            val (id, _) = made$name()
            |            val before = value(${ImportGenerator.literal(held)}).toInt()
            |            execute(${ImportGenerator.literal(set)} + key$name(id))
            |            assertNull(read(id, "${one.path}").body[$wire])
            |            assertEquals(200, change$name(id, "*").status)
            |            // What a form sends back: nothing, as it read.
            |            assertEquals(200, send(HttpMethod.PATCH, "${one.path}/${'$'}id", mapOf($wire to null), "*").status)
            |            assertEquals(before + 1, value(${ImportGenerator.literal(held)}).toInt())
            |        }
            |
            """.trimMargin()
    }

    private fun failedInsert(
        one: Writing,
        part: GenPart,
    ): String {
        val name = one.name
        val table = one.tableName(part)
        val count = "SELECT COUNT(*) FROM ${tables.tableName(one.entity.schema, one.root)}"
        // A rule of the other application that the module does not know. MySQL checks a new constraint against the rows
        // there are, so it is a trigger there.
        val trigger = "${tables.quote(one.entity.schema)}.eolent_test_refuses"
        val add =
            if (mysql) {
                "CREATE TRIGGER $trigger BEFORE INSERT ON $table FOR EACH ROW SIGNAL SQLSTATE '45000'"
            } else {
                "ALTER TABLE $table ADD CONSTRAINT eolent_test_refuses CHECK (false) NOT VALID"
            }
        val drop = if (mysql) "DROP TRIGGER $trigger" else "ALTER TABLE $table DROP CONSTRAINT eolent_test_refuses"
        return """
            |
            |        @Test
            |        fun `$name whose insert into a further table fails leaves nothing`() {
            |            val before = value(${ImportGenerator.literal(count)})
            |            execute(${ImportGenerator.literal(add)})
            |            try {
            |                val refused = create$name()
            |                assertEquals(409, refused.status, refused.body.toString())
            |                assertEquals("Eolent.RefusedByDatabase", refused.body["code"])
            |            } finally {
            |                execute(${ImportGenerator.literal(drop)})
            |            }
            |            assertEquals(before, value(${ImportGenerator.literal(count)}))
            |        }
            |
            """.trimMargin()
    }

    // The rows of the record go, in the tables it has a row in, and only at the version that was read.
    private fun deleted(one: Writing): String {
        val name = one.name
        val counts =
            one.parts.joinToString("\n") {
                "                    ${ImportGenerator.literal("SELECT COUNT(*) FROM ${one.tableName(it)}")},"
            }
        val stale =
            if (one.entity.versioned) {
                "\n            assertEquals(428, send(HttpMethod.DELETE, \"${one.path}/${'$'}id\").status)" +
                    "\n            execute(${ImportGenerator.literal(one.update(one.parts.first()))} + key$name(id))" +
                    "\n            assertEquals(412, send(HttpMethod.DELETE, \"${one.path}/${'$'}id\", ifMatch = version).status)"
            } else {
                ""
            }
        val now = if (one.entity.versioned) ", ifMatch = read(id, \"${one.path}\").tag" else ""
        return """
            |
            |        @Test
            |        fun `$name is deleted with all its rows and only at the version that was read`() {
            |            val tables =
            |                listOf(
            |$counts
            |                )
            |            val before = tables.map { value(it) }
            |            val (id, ${if (one.entity.versioned) "version" else "_"}) = made$name()$stale
            |            assertEquals(204, send(HttpMethod.DELETE, "${one.path}/${'$'}id"$now).status)
            |            assertEquals(404, read(id, "${one.path}").status)
            |            assertEquals(before, tables.map { value(it) })
            |            assertEquals(404, send(HttpMethod.DELETE, "${one.path}/${'$'}id", ifMatch = "*").status)
            |        }
            |
            """.trimMargin()
    }

    // A value a request may give for a property that is no reference, as a Kotlin literal.
    private fun sample(
        property: GenProperty,
        number: Int,
    ): String {
        val source = property.column.source
        source.codes?.firstOrNull()?.let { return literalOf(property, it.name ?: it.value) }
        return when (property.type) {
            "String" -> {
                val text = if (source.length == 1) "$number" else "w$number"
                ImportGenerator.literal(text)
            }

            "Int", "Long" -> {
                "$number"
            }

            "BigDecimal" -> {
                val precision = source.precision
                val scale = source.scale
                if (precision != null && scale != null && precision <= scale) "0" else "$number"
            }

            "Boolean" -> {
                "true"
            }

            "LocalDate" -> {
                "\"2024-05-0$number\""
            }

            "Instant", "LocalDateTime" -> {
                "\"2024-05-0${number}T10:00:00Z\""
            }

            else -> {
                "\"00000000-0000-4000-8000-000000000009\""
            }
        }
    }

    private fun literalOf(
        property: GenProperty,
        value: String,
    ): String =
        if (property.type in setOf("Int", "Long", "Boolean", "BigDecimal") &&
            property.column.source.codes == null
        ) {
            value
        } else {
            ImportGenerator.literal(value)
        }

    private companion object {
        const val FAR = 30000
        const val FAR_IN_A_BYTE = 200
    }
}
