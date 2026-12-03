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
}
