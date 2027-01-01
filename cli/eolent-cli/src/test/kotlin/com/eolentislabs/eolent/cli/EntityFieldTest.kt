package com.eolentislabs.eolent.cli

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EntityFieldTest {
    @Test
    fun `a keyword of Kotlin or SQL is refused as a field name`() {
        for (name in listOf("class", "object", "order", "group", "user", "currentUser")) {
            val (fields, problem) = EntityField.parseAll(listOf("$name:string"))
            assertEquals(emptyList(), fields)
            assertTrue(problem!!.contains("keyword"), problem)
        }
        assertNull(EntityField.parseAll(listOf("orderNumber:string:required", "className:string")).second)
    }

    @Test
    fun `a string field takes fixed values and a default`() {
        val (fields, problem) =
            EntityField.parseAll(listOf("title:string:required", "status:string:required:values=Open|InProgress|Closed:default=Open:20"))
        assertNull(problem)
        assertEquals(listOf("Open", "InProgress", "Closed"), fields[1].values)
        assertEquals("Open", fields[1].default)
        assertEquals(20, fields[1].length)
    }

    @Test
    fun `values and their default are checked`() {
        val refused =
            mapOf(
                "count:int:values=One|Two" to "for a string field",
                "status:string:values=open|Closed" to "PascalCase codes",
                "status:string:values=Open|Open" to "given twice",
                "status:string:values=Open|Closed:default=Gone" to "one of its values",
                "status:string:default=Open" to "one of its values",
                "status:string:values=Open|InProgress:5" to "longer than its length",
            )
        for ((field, expected) in refused) {
            val problem = EntityField.parseAll(listOf("title:string:required", field)).second
            assertTrue(problem?.contains(expected) == true, "$field: $problem")
        }
    }

    @Test
    fun `a required text field names the rows before an optional one, and a field of values only when there is no other`() {
        fun name(vararg specs: String): String {
            val (fields, problem) = EntityField.parseAll(specs.toList())
            assertEquals(null, problem)
            return EntityCode("Ticket", fields, ApiRoute("tickets", "ticket")).name.wire
        }
        val status = "status:string:required:values=Open|Closed"
        assertEquals("title", name(status, "note:string", "title:string:required"))
        assertEquals("note", name(status, "note:string", "count:int:required"))
        assertEquals("status", name(status, "count:int:required"))
        assertEquals("id", name("count:int:required", "code:string:server", "apiToken:secret"))
    }

    @Test
    fun `a create without a field of values takes its default, and any value is checked`() {
        val (fields, _) = EntityField.parseAll(listOf("title:string:required", "status:string:required:values=Open|Closed:default=Open"))
        val values = EntityCode("Ticket", fields, ApiRoute("tickets", "ticket")).values()
        assertTrue(
            values
                .getValue(
                    "CreateValues",
                ).contains("(it == null || it !in Ticket.STATUS_VALUES)) Fields.invalid(\"status\") } ?: \"Open\""),
        )
        assertTrue(values.getValue("DomainConstants").contains("val STATUS_VALUES: Set<String> = setOf(\"Open\", \"Closed\")"))
        val tests = ReferenceTests(ReferredEntity("Ticket", "Tickets", fields), "app.tracker", create = true) { error("none") }
        assertTrue(tests.values().getValue("TestCreateBody").contains("\"status\" to \"Open\""))
    }

    @Test
    fun `a required reference is allowed, filters the list, and the test makes its row first`() {
        val (fields, problem) = EntityField.parseAll(listOf("body:string:required", "ticketId:guid:required:ref=Ticket"))
        assertNull(problem)
        val values = EntityCode("Comment", fields, ApiRoute("comments", "comment")).values()
        assertEquals(", ListFilter(\"ticketId\", ListFilterType.UUID)", values.getValue("ReferenceFilters"))
        assertTrue(values.getValue("ReferenceChecks").contains("if (!store.existsTicket(comment.ticketId)) Fields.invalid(\"ticketId\")"))
        val project = ReferredEntity("Project", "Projects", EntityField.parseAll(listOf("name:string:required")).first)
        val ticket =
            ReferredEntity(
                "Ticket",
                "Tickets",
                EntityField.parseAll(listOf("title:string:required", "projectId:guid:required:ref=Project")).first,
            )
        val tests =
            ReferenceTests(ReferredEntity("Comment", "Comments", fields), "app.tracker", create = true) {
                mapOf("Ticket" to ticket, "Project" to project).getValue(it)
            }
        val test = tests.values()
        assertEquals("\"body\" to \"a body\", \"ticketId\" to newTicket()", test.getValue("TestCreateBody"))
        assertTrue(test.getValue("TestHelpers").contains("\"projectId\" to newProject()"), "the ticket's own required project first")
        assertTrue(test.getValue("TestHelpers").contains("private fun newProject()"))
        assertEquals("import app.tracker.application.Projects\nimport app.tracker.application.Tickets", test.getValue("TestImports"))
        assertTrue("CreateRequiredReference" in tests.flags())
    }

    @Test
    fun `the generated test sends texts that fit their fields`() {
        for (length in listOf(1, 3, 8, 9)) {
            val (fields, _) = EntityField.parseAll(listOf("title:string:required:$length", "code:string:required:3"))
            val values = EntityCode("Ticket", fields, ApiRoute("tickets", "ticket")).values()
            val names = values.filterKeys { it.startsWith("Test") && it != "TestSearch" }.values
            assertTrue(names.all { it.length <= length }, "$length: $names")
            assertEquals(names.size, names.toSet().size, "$length: $names")
            val search = values.getValue("TestSearch")
            assertEquals(listOf(values.getValue("TestFirst")), names.filter { it.contains(search, ignoreCase = true) })
            val tests = ReferenceTests(ReferredEntity("Ticket", "Tickets", fields), "app.tracker", create = true) { error("none") }
            val title = "a title".takeIf { it.length <= length } ?: "title".take(length)
            assertEquals(""""title" to "$title", "code" to "cod"""", tests.values().getValue("TestCreateBody"))
        }
    }

    @Test
    fun `the generated test sends a decimal that fits the precision and scale`() {
        val expected = mapOf("10,2" to "12.50", "3,2" to "1.50", "3,3" to "0.5", "10,0" to "12", "1,0" to "1", "2,1" to "1.50")
        for ((precision, sample) in expected) {
            val (fields, problem) = EntityField.parseAll(listOf("title:string:required", "rate:decimal:required:precision=$precision"))
            assertNull(problem)
            assertEquals(""""$sample"""", testSample(fields[1]), precision)
            val (p, s) = precision.split(',').map(String::toInt)
            val number = java.math.BigDecimal(sample).stripTrailingZeros()
            assertTrue(number.scale() <= s && number.precision() - number.scale() <= p - s, precision)
        }
    }

    @Test
    fun `text is a long string with limits of its own, which never names a row`() {
        val (fields, problem) = EntityField.parseAll(listOf("body:text:required", "title:string", "notes:TEXT:40000"))
        assertNull(problem)
        assertEquals(listOf(FieldType.STRING, FieldType.STRING, FieldType.STRING), fields.map { it.type })
        assertEquals(listOf(true, false, true), fields.map { it.long })
        assertEquals(listOf(20000, 100, 40000), fields.map { it.length })
        assertEquals("title", EntityCode("Memo", fields, ApiRoute("memos", "memo")).name.wire)
        assertEquals("id", EntityCode("Memo", fields.take(1), ApiRoute("memos", "memo")).name.wire)
    }

    @Test
    fun `a group is a title of letters, digits and single spaces`() {
        val (fields, problem) =
            EntityField.parseAll(
                listOf("title:string:required", "street:string:group=Billing address", "city:string:group=billing Address"),
            )
        assertNull(problem)
        assertEquals("Billing address", fields[1].group)
        assertEquals("billingAddress", groupName(fields[1].group!!))
        val refused =
            mapOf(
                "title:string:4001" to "give the type text",
                "body:text:40001" to "the longest long text",
                "body:text:values=Open" to "for a string field",
                "body:string:group=" to "title of a group",
                "body:string:group=Two  spaces" to "single spaces",
                "body:string:group=1st" to "starting with a letter",
                "body:string:server:group=Notes" to "no screen shows",
                "body:string:group=A:group=B" to "given twice",
            )
        for ((field, expected) in refused) {
            val message = EntityField.parseAll(listOf("name:string:required", field)).second
            assertTrue(message?.contains(expected) == true, "$field: $message")
        }
    }

    @Test
    fun `json is an object of any shape, which no list carries and nothing names a row by`() {
        val (fields, problem) = EntityField.parseAll(listOf("attributes:json", "meta:JSON:required:500", "name:string"))
        assertNull(problem)
        assertEquals(listOf("JsonField?", "JsonField", "String?"), fields.map { it.kotlinType })
        assertEquals(listOf(20_000, 500, 100), fields.map { it.length })
        assertEquals(listOf(true, true, false), fields.map { it.unlisted })
        assertEquals("name", RowName("Thing", fields, null).text?.name)
        for ((text, expected) in listOf(
            "attributes:json:40001" to "the longest JSON field",
            "attributes:json:values=Open" to "for a string field",
            "attributes:json:ref=Thing" to "ref=Entity is for a guid field",
            "attributes:json:required:sortable" to "not sorted by",
            "attributes:json:required:filterable" to "not filtered by",
        )) {
            assertContains(EntityField.parse(text).second.orEmpty(), expected)
        }
        val code = EntityCode("Thing", fields, ApiRoute("things", "thing")).values()
        assertContains(
            code.getValue("CreateValues"),
            "Fields.required(JsonField.read(body[\"meta\"], \"/meta\", Thing.MAX_META), \"meta\")",
        )
        assertContains(code.getValue("AuditPuts"), ".apply { replace(\"attributes\", thing.attributes?.audited()) }")
        assertContains(code.getValue("PostgresColumns"), "attributes jsonb,")
        assertContains(code.getValue("MysqlColumns"), "meta json not null,")
    }
}
