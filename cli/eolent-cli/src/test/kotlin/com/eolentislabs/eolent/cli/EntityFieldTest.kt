package com.eolentislabs.eolent.cli

import kotlin.test.Test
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
    fun `a field of values does not name the rows`() {
        val (alone, problem) = EntityField.parseAll(listOf("status:string:required:values=Open|Closed"))
        assertEquals(emptyList(), alone)
        assertTrue(problem!!.contains("without values"))
        val (fields, _) = EntityField.parseAll(listOf("status:string:required:values=Open|Closed", "title:string:required"))
        assertEquals("title", EntityCode("Ticket", fields).display.name)
    }

    @Test
    fun `a create without a field of values takes its default, and any value is checked`() {
        val (fields, _) = EntityField.parseAll(listOf("title:string:required", "status:string:required:values=Open|Closed:default=Open"))
        val values = EntityCode("Ticket", fields).values()
        assertTrue(values.getValue("CreateValues").contains("Ticket.STATUS_VALUES) Fields.invalid(\"status\") } ?: \"Open\""))
        assertTrue(values.getValue("DomainConstants").contains("val STATUS_VALUES: Set<String> = setOf(\"Open\", \"Closed\")"))
        assertTrue(values.getValue("TestCreateBody").contains("\"status\" to \"Open\""))
    }
}
