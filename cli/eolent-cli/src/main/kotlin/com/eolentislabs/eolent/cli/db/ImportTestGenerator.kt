package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.ApiNames
import com.eolentislabs.eolent.cli.Application
import com.eolentislabs.eolent.cli.Isolation
import com.eolentislabs.eolent.cli.ModuleNames

/**
 * The test of an imported module, in the application's tests: tables made from the reports (the module's own and those of
 * the modules it refers to) with three rows each and no constraints but the keys, and the module read over HTTP.
 *
 * The generated test is text, as eolent-dotnet has it in its generator.
 */
@Suppress("TooManyFunctions", "LongMethod", "CyclomaticComplexMethod", "StringShouldBeRawString")
internal class ImportTestGenerator(
    private val app: Application,
    private val names: ModuleNames,
    private val module: GenModule,
    /** The modules it refers to, directly or not, with their names. */
    private val others: List<Pair<GenModule, ModuleNames>>,
    private val seeded: Isolation.Seeded,
) {
    private val mysql = module.report.database == DbKind.MYSQL.provider

    /** The test of the reads, and of the writers where the module writes. */
    fun files(): List<GenFile> {
        val reads = file()
        if (module.entities.none { it.writable }) return listOf(reads)
        return listOf(reads, ImportWriteTestGenerator(module, others.map { it.first }, this).file())
    }

    private fun file(): GenFile {
        val name = "${module.name}ImportTest"
        val text = template(name, module.entities.joinToString("") { entityTests(it) })
        return source(name, text, listOf("org.springframework.test.web.servlet.client.RestTestClient", "kotlin.test.assertNotEquals"))
    }

    private val bound: String
        get() =
            if (app.single) {
                ""
            } else {
                val settings =
                    (
                        others.map {
                            it.second
                        } + names
                    ).joinToString { "\"eolent.bound-tenants.${it.kebab}=\" + DevTokens.TENANT" }
                ", properties = [$settings]"
            }

    /** A test class as a file of the application's tests, with the imports its [text] needs. */
    fun source(
        name: String,
        text: String,
        more: List<String>,
    ): GenFile {
        val imports =
            listOfNotNull(
                "com.eolentislabs.eolent.kernel.security.Caller",
                "com.eolentislabs.eolent.kernel.security.PrincipalKind",
                "com.eolentislabs.eolent.web.platform.OwnTokenIssuer",
                "org.junit.jupiter.api.BeforeAll",
                "org.springframework.beans.factory.annotation.Autowired",
                "org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient",
                "org.springframework.boot.test.context.SpringBootTest",
                "org.springframework.test.context.ActiveProfiles",
                "org.springframework.test.context.DynamicPropertyRegistry",
                "org.springframework.test.context.DynamicPropertySource",
                if (mysql) "org.testcontainers.mysql.MySQLContainer" else "org.testcontainers.postgresql.PostgreSQLContainer",
                "java.sql.DriverManager",
                "java.util.UUID",
                "kotlin.test.Test",
                "kotlin.test.assertEquals",
                "kotlin.test.assertNotNull",
                "kotlin.test.assertNull".takeIf { "assertNull(" in text },
                "kotlin.test.assertTrue".takeIf { "assertTrue(" in text },
            ).plus(more.filter { !it.startsWith("kotlin.test.assert") || "${it.substringAfterLast('.')}(" in text })
                .distinct()
                .sorted()
        val full = "package ${app.pkg}\n\n" + imports.joinToString("") { "import $it\n" } + "\n" + text
        return GenFile("src/test/kotlin/${app.pkg.replace('.', '/')}/$name.kt", full)
    }

    private fun template(
        name: String,
        tests: String,
    ): String {
        val tenant = if (app.single) "One tenant: the built-in one is the bound tenant." else "The development tenant is the bound tenant."
        val second =
            if (seeded.isolation) {
                "\n        private val secondToken =\n" +
                    "            tokens.issue(\n" +
                    "                Caller(PrincipalKind.USER, UUID.fromString(DevTokens.SECOND_ADMINISTRATOR), " +
                    "UUID.fromString(DevTokens.SECOND_TENANT)),\n" +
                    "            )\n"
            } else {
                ""
            }
        val helpers =
            """
            |$second
            |        private fun read(
            |            path: String,
            |            bearer: String = token,
            |            vararg values: Any,
            |        ): Pair<Int, Map<*, *>> {
            |            val answer =
            |                client
            |                    .get()
            |                    .uri(path, *values)
            |                    .header("Authorization", "Bearer ${'$'}bearer")
            |                    .exchange()
            |                    .returnResult(Map::class.java)
            |            return answer.status.value() to assertNotNull(answer.responseBody)
            |        }
            |
            |        private fun page(
            |            path: String,
            |            vararg values: Any,
            |        ): List<Map<*, *>> {
            |            val (status, body) = read(path, token, *values)
            |            assertEquals(200, status)
            |            return (body["items"] as List<*>).map { it as Map<*, *> }
            |        }
            |
            """.trimMargin()
        val doc =
            """
            |/**
            | * The ${module.name} module over HTTP, on a real database with the tables of the other application, which are made here
            | * from the import report with three rows each. $tenant
            | */
            """.trimMargin()
        return testClass(name, doc, helpers + tests)
    }

    /** A class of tests over HTTP with a database of its own, whose tables are those of the reports; [body] is its members. */
    fun testClass(
        name: String,
        doc: String,
        body: String,
    ): String {
        val statements = statements().joinToString("\n") { "                    ${ImportGenerator.literal(it)}," }
        val container = if (mysql) "MySQLContainer(\"mysql:9.7\")" else "PostgreSQLContainer(\"postgres:18\")"
        // The tables of another application are made by the database's owner: on MySQL the schema is a database of its own.
        val user = if (mysql) "\"root\"" else "database.username"
        val grants =
            if (mysql) {
                (others.map { it.first } + module).map { it.report.schema }.distinct().joinToString("") {
                    val grant = "GRANT ALL PRIVILEGES ON ${quote(it)}.* TO "
                    "\n                        statement.execute(\"${ImportGenerator.escaped(grant)}'\${database.username}'@'%'\")"
                }
            } else {
                ""
            }
        val header =
            """
            |@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT$bound)
            |@ActiveProfiles("dev")
            |@AutoConfigureRestTestClient
            |class $name
            |    @Autowired
            |    constructor(
            |        private val client: RestTestClient,
            |        private val tokens: OwnTokenIssuer,
            |    ) {
            |        private val token =
            |            tokens.issue(Caller(PrincipalKind.USER, UUID.fromString(DevTokens.ADMINISTRATOR), UUID.fromString(DevTokens.TENANT)))
            """.trimMargin()
        val companion =
            """
            |        companion object {
            |            private val database = $container.also { it.start() }
            |
            |            private fun connect() = DriverManager.getConnection(database.jdbcUrl, $user, database.password)
            |
            |            private fun execute(statement: String) {
            |                connect().use { connection ->
            |                    connection.createStatement().use { it.execute(statement) }
            |                }
            |            }
            |
            |            @JvmStatic
            |            @BeforeAll
            |            @Suppress("UNUSED_PARAMETER") // Asked for so that the application has started and made its own tables.
            |            fun tables(
            |                @Autowired tokens: OwnTokenIssuer,
            |            ) {
            |                connect().use { connection ->
            |                    connection.createStatement().use { statement ->
            |                        SCHEMA.forEach(statement::execute)$grants
            |                    }
            |                }
            |            }
            |
            |            private val SCHEMA =
            |                listOf(
            |$statements
            |                )
            |
            |            @JvmStatic
            |            @DynamicPropertySource
            |            fun database(registry: DynamicPropertyRegistry) {
            |                registry.add("spring.datasource.url") { database.jdbcUrl }
            |                registry.add("spring.datasource.username") { database.username }
            |                registry.add("spring.datasource.password") { database.password }
            |            }
            |        }
            |    }
            |
            """.trimMargin()
        return "$doc\n$header\n$body\n$companion"
    }

    private fun entityTests(entity: GenEntity): String {
        val path = "/api/v1/${ApiNames.apiPath(entity.plural)}"
        val words = entity.name
        val tests = StringBuilder()
        val parts =
            entity.properties.filter { it.part.optional }.joinToString("") {
                "\n            assertNotNull(record[\"${it.name}\"])"
            }
        // A number that people use is searched by the number itself: the rows of the test have the keys 1, 2 and so on.
        val asked = if (entity.number != null) "2" else entity.display?.let { sample(it.column.source, 2) }
        val search = asked?.let { "\n            assertEquals(1, page(\"$path?q=$it\").size)" }.orEmpty()
        val codes =
            entity.searched.filterNot { it.part.optional }.joinToString("") {
                val value = sample(it.column.source, 2)
                "\n            assertTrue(page(\"$path?q=$value\").any { found -> found[\"${it.name}\"] == \"$value\" })"
            }
        // Dates and times without a zone arrive as the columns hold them, whatever zone the test runs in.
        val values =
            entity.properties.filter { !it.part.optional }.joinToString("") {
                when (it.column.type) {
                    "LocalDate" -> "\n            assertEquals(\"2024-01-01\", items.first()[\"${it.name}\"])"
                    "LocalDateTime" -> "\n            assertEquals(\"2024-01-01T10:00:00Z\", items.first()[\"${it.name}\"])"
                    else -> ""
                }
            }
        tests.append(
            """
            |
            |        @Test
            |        fun `$words list pages by a cursor in the order of the key`() {
            |            val (status, first) = read("$path?limit=2")
            |            assertEquals(200, status)
            |            val items = (first["items"] as List<*>).map { it as Map<*, *> }
            |            assertEquals(2, items.size)
            |            val (_, second) = read("$path?limit=2&cursor=${'$'}{first["nextCursor"]}")
            |            val rest = (second["items"] as List<*>).map { it as Map<*, *> }
            |            assertNull(second["nextCursor"])
            |            assertEquals($ROWS, (items + rest).map { it["id"] }.distinct().size)
            |            val (found, record) = read("$path/${'$'}{items.first()["id"]}")
            |            assertEquals(200, found)
            |            assertEquals(items.first()["id"], record["id"])$values$parts
            |            assertEquals(1, page("$path?filter[id]=${'$'}{record["id"]}").size)$search$codes
            |            assertEquals(404, read("$path/${'$'}{UUID.randomUUID()}").first)
            |        }
            |
            """.trimMargin(),
        )
        entity.sorts.forEach { tests.append(sortTest(words, path, it)) }
        entity.filters.forEach { tests.append(filterTest(words, path, it)) }
        if (entity.versioned) tests.append(versionTest(entity, path))
        entity.properties
            .filter {
                it.column.source.use == "reference" && it.column.source.references
                    ?.enforced != true
            }.forEach { tests.append(danglingTest(entity, path, it)) }
        if (seeded.isolation) {
            tests.append(
                """
                |
                |        @Test
                |        fun `$words is not seen in another tenant`() {
                |            val id = page("$path").first()["id"]
                |            val (status, body) = read("$path", secondToken)
                |            assertEquals(200, status)
                |            assertEquals(emptyList<Any>(), body["items"])
                |            assertEquals(404, read("$path/${'$'}id", secondToken).first)
                |        }
                |
                """.trimMargin(),
            )
        }
        if (seeded.noRole) {
            tests.append(
                """
                |
                |        @Test
                |        fun `$words needs its read permission`() {
                |            val none = tokens.issue(Caller(PrincipalKind.USER, UUID.fromString(DevTokens.NO_ROLE_USER), UUID.fromString(DevTokens.TENANT)))
                |            assertEquals(403, read("$path", none).first)
                |        }
                |
                """.trimMargin(),
            )
        }
        return tests.toString()
    }

    // Every order is paged one record at a time, both ways, on the database.
    private fun sortTest(
        entity: String,
        path: String,
        sort: GenListed,
    ): String =
        """
        |
        |        @Test
        |        fun `$entity list is paged in the order of ${sort.wire}`() {
        |            for (sort in listOf("${sort.wire}", "-${sort.wire}")) {
        |                val seen = mutableListOf<Any?>()
        |                var cursor: Any? = null
        |                do {
        |                    val next = cursor?.let { "&cursor=${'$'}it" }.orEmpty()
        |                    val (status, body) = read("$path?sort=${'$'}sort&limit=1${'$'}next")
        |                    assertEquals(200, status)
        |                    (body["items"] as List<*>).forEach { seen += (it as Map<*, *>)["id"] }
        |                    cursor = body["nextCursor"]
        |                } while (cursor != null && seen.size <= $ROWS)
        |                assertEquals($ROWS, seen.size)
        |                assertEquals($ROWS, seen.distinct().size)
        |            }
        |        }
        |
        """.trimMargin()

    // Every filter is asked for what a record holds, on the database.
    private fun filterTest(
        entity: String,
        path: String,
        filter: GenListed,
    ): String =
        """
        |
        |        @Test
        |        fun `$entity list is filtered by ${filter.wire}`() {
        |            // A comma separates the values of a filter.
        |            val record = page("$path").firstOrNull { it["${filter.wire}"]?.toString()?.contains(',') == false } ?: return
        |            // The value goes in as a variable of the address, so that what it holds is encoded.
        |            val found = page("$path?filter[${filter.wire}]={value}", record["${filter.wire}"]!!)
        |            assertTrue(found.any { it["id"] == record["id"] })
        |            assertTrue(found.all { it["${filter.wire}"] == record["${filter.wire}"] })
        |        }
        |
        """.trimMargin()

    private fun versionTest(
        entity: GenEntity,
        path: String,
    ): String {
        val lines = StringBuilder()
        var seen = "record[\"version\"]"
        entity.parts.forEachIndexed { index, part ->
            val table = part.table
            val key = table.source.columns.first { it.use == "key" }
            val change = touch(table)
            val statement = "UPDATE ${tableName(entity.schema, table)} SET $change WHERE ${quote(table.keyColumn)} = ${value(key, 1)}"
            val after = "after${index + 1}"
            lines.append("\n            execute(${ImportGenerator.literal(statement)})")
            lines.append("\n            val $after = read(\"$path/\${record[\"id\"]}\").second[\"version\"]")
            lines.append("\n            assertNotEquals($seen, $after)")
            seen = after
        }
        return """
            |
            |        @Test
            |        fun `${entity.name} version changes when any of its rows does`() {
            |            val record = page("$path?limit=1").first()$lines
            |        }
            |
            """.trimMargin()
    }

    /** What the other application sets on a row of [table] so that the record's version changes. */
    fun touch(table: GenTable): String {
        val reused = table.columns.firstOrNull { it.source.column == table.versionColumn }
        return when {
            table.versionColumn == AdoptionMarks.VERSION -> {
                "${quote(AdoptionMarks.VERSION)} = CURRENT_TIMESTAMP(6) + INTERVAL 1 SECOND"
            }

            reused != null -> {
                "${quote(reused.source.column)} = ${value(reused.source, CHANGED)}"
            }

            else -> {
                "${quote(table.keyColumn)} = ${quote(table.keyColumn)}"
            }
        }
    }

    private fun danglingTest(
        entity: GenEntity,
        path: String,
        property: GenProperty,
    ): String {
        val table = property.part.table
        val key = table.source.columns.first { it.use == "key" }
        val source = property.column.source

        fun set(row: Int) =
            ImportGenerator.literal(
                "UPDATE ${tableName(entity.schema, table)} SET ${quote(source.column)} = ${value(source, row)} " +
                    "WHERE ${quote(table.keyColumn)} = ${value(key, 1)}",
            )
        return """
            |
            |        @Test
            |        fun `${entity.name} is shown when ${property.name} names a record that is gone`() {
            |            val id = page("$path?limit=1").first()["id"]
            |            execute(${set(CHANGED)})
            |            try {
            |                val (status, record) = read("$path/${'$'}id")
            |                assertEquals(200, status)
            |                assertNull(record["${property.name}"])
            |                assertEquals($ROWS, page("$path").size)
            |            } finally {
            |                execute(${set(1)})
            |            }
            |        }
            |
            """.trimMargin()
    }

    // The statements that make the tables and their rows. A table that two modules map is made once.
    private fun statements(): List<String> {
        val modules = others.map { it.first } + module
        val statements = mutableListOf<String>()
        modules.map { it.report.schema }.distinct().forEach {
            statements += if (mysql) "CREATE DATABASE IF NOT EXISTS ${quote(it)}" else "CREATE SCHEMA IF NOT EXISTS ${quote(it)}"
        }
        val made = mutableSetOf<String>()
        var number = 0
        for (one in modules) {
            for (table in one.tables) {
                val name = tableName(one.report.schema, table)
                if (!made.add(name)) continue
                number++
                statements += create(name, table)
                statements += insert(name, table, number)
            }
        }
        return statements
    }

    private fun create(
        name: String,
        table: GenTable,
    ): String {
        val key = table.source.columns.first { it.use == "key" }
        // The database gives the key of a new record, above those of the rows made here.
        val generated =
            when {
                !table.keyGenerated || key.databaseType.substringBefore('(').substringBefore(' ') !in NUMERIC -> ""
                mysql -> " AUTO_INCREMENT"
                else -> " GENERATED BY DEFAULT AS IDENTITY (START WITH $FIRST_NEW_KEY)"
            }
        val columns = mutableListOf("${quote(table.keyColumn)} ${key.databaseType}$generated PRIMARY KEY")
        if (table.identifierMember == "id") {
            val given = if (mysql) "binary(16) NOT NULL DEFAULT (UUID_TO_BIN(UUID()))" else "uuid NOT NULL DEFAULT gen_random_uuid()"
            columns += "${quote("eolent_id")} $given UNIQUE"
        }
        if (table.versionColumn == AdoptionMarks.VERSION) {
            columns += "${quote(AdoptionMarks.VERSION)} timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)"
        }
        columns +=
            table.columns.map {
                // A MySQL timestamp without a word on NULL may be NOT NULL with a default of its own: say which it is.
                val nullability = if (it.source.nullable) " NULL" else " NOT NULL"
                "${quote(it.source.column)} ${it.source.databaseType}$nullability${defaultOf(it)}"
            }
        return "CREATE TABLE $name (${columns.joinToString()})"
    }

    // What the database itself gives a column that a create leaves alone.
    private fun defaultOf(column: GenColumn): String {
        val source = column.source
        val left = column.written == null && source.use !in setOf("field", "reference") && !source.nullable
        if (!column.defaulted && !left) return ""
        val value = value(source, 1)
        return if (mysql) " DEFAULT ($value)" else " DEFAULT $value"
    }

    private fun insert(
        name: String,
        table: GenTable,
        number: Int,
    ): String {
        val key = table.source.columns.first { it.use == "key" }
        val names = mutableListOf(quote(table.keyColumn))
        if (table.identifierMember == "id") names += quote("eolent_id")
        names += table.columns.map { quote(it.source.column) }
        val rows =
            (1..ROWS).map { row ->
                val values = mutableListOf(value(key, row))
                if (table.identifierMember == "id") values += uuid("00000000-0000-4000-9000-%012x".format(number * ID_STEP + row))
                values += table.columns.map { value(it.source, row) }
                "(${values.joinToString()})"
            }
        return "INSERT INTO $name (${names.joinToString()}) VALUES ${rows.joinToString()}"
    }

    fun uuid(text: String): String = if (mysql) "UUID_TO_BIN('$text')" else "'$text'"

    // A value of the column's type for a row: the rows of a table differ, and the row with the same number is the one a
    // reference names.
    fun value(
        column: ReportColumn,
        row: Int,
    ): String {
        val type = column.databaseType.substringBefore('(').substringBefore(' ')
        val codes = column.codes
        val numeric = type in NUMERIC
        if (!codes.isNullOrEmpty()) {
            val code = codes[(row - 1) % codes.size].value
            return if (numeric) code else string(code)
        }
        if (column.databaseType == "tinyint(1)") return (row % 2).toString()
        if (numeric) {
            // A decimal without digits before the point holds no whole number.
            val precision = column.precision
            val scale = column.scale
            return if (precision != null && scale != null && precision <= scale) "0" else row.toString()
        }
        return when (type) {
            "bool", "boolean" -> if (row % 2 == 1) "true" else "false"
            "bit" -> "b'${row % 2}'"
            "uuid" -> "'00000000-0000-4000-8000-%012x'".format(row)
            "binary" -> uuid("00000000-0000-4000-8000-%012x".format(row))
            "date" -> "'2024-01-0$row'"
            "timestamp", "timestamptz", "datetime" -> "'2024-01-0$row 10:00:00'"
            else -> string(sample(column, row))
        }
    }

    private fun string(value: String): String {
        val escaped = if (mysql) value.replace("\\", "\\\\") else value
        return "'${escaped.replace("'", "''")}'"
    }

    private fun sample(
        column: ReportColumn,
        row: Int,
    ): String = if (column.length == 1) row.toString() else "v$row"

    fun quote(name: String): String = if (mysql) "`${name.replace("`", "``")}`" else "\"${name.replace("\"", "\"\"")}\""

    fun tableName(
        schema: String,
        table: GenTable,
    ): String = quote(schema) + "." + quote(table.source.table)

    private companion object {
        const val ROWS = 3

        /** A value of no row: what a reference is set to for a record that is gone, and a version column to for a change. */
        const val CHANGED = 9
        const val FIRST_NEW_KEY = 100
        const val ID_STEP = 16
        val NUMERIC =
            setOf("int", "integer", "int2", "int4", "int8", "bigint", "smallint", "mediumint", "tinyint", "numeric", "decimal")
    }
}
