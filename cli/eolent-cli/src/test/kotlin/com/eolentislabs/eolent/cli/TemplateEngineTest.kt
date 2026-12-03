package com.eolentislabs.eolent.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TemplateEngineTest {
    private val engine = TemplateEngine(mapOf("Entity" to "Ticket", "Plural" to "Tickets"), setOf("Delete"))

    @Test
    fun `replaces placeholders`() {
        assertEquals("class Ticket // Tickets", engine.render("class {{Entity}} // {{Plural}}"))
    }

    @Test
    fun `keeps a block whose flag is on and drops one whose flag is off`() {
        val template = "a{{#Delete}} delete{{/Delete}}{{#Create}} create{{/Create}}{{^Create}} read-only{{/Create}}"
        assertEquals("a delete read-only", engine.render(template))
    }

    @Test
    fun `refuses an unknown placeholder`() {
        assertFailsWith<IllegalStateException> { engine.render("{{Module}}") }
    }

    @Test
    fun `refuses an unclosed block`() {
        assertFailsWith<IllegalStateException> { engine.render("{{#Delete}} never closed") }
    }

    @Test
    fun `refuses a block closed by another name`() {
        assertFailsWith<IllegalStateException> { engine.render("{{#Delete}}x{{/Create}}") }
    }

    @Test
    fun `leaves Kotlin and JSON braces alone`() {
        val code = "fun f() { mapOf(\"a\" to \"\${'$'}{x}\") } // {\"json\": {}}"
        assertEquals(code, engine.render(code))
    }
}
