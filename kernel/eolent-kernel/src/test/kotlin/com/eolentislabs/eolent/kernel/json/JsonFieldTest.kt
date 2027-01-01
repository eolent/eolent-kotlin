package com.eolentislabs.eolent.kernel.json

import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JsonFieldTest {
    private val mapper = JsonMapper.builder().build()

    private fun of(json: String): JsonField = JsonField.of(mapper.readTree(json))

    @Test
    fun `the text has no insignificant white space and writes a whole number as one`() {
        assertEquals("""{"a":1,"b":[1.5,null,true],"c":2}""", of("""{ "a" : 1.0, "b" : [ 1.50, null, true ], "c": 2e0 }""").text)
    }

    @Test
    fun `of two members with one name the last is kept`() {
        assertEquals("""{"a":2}""", JsonField.parse("""{"a":1,"a":2}""").text)
    }

    @Test
    fun `values are equal as JSON`() {
        assertEquals(of("""{"a":1,"b":{"c":2.5}}"""), of("""{"b":{"c":2.50},"a":1.0}"""))
        assertEquals(of("""{"a":1,"b":2}""").hashCode(), of("""{"b":2,"a":1}""").hashCode())
    }

    @Test
    fun `only an object is a value`() {
        for (json in listOf("[]", "\"a\"", "1", "true", "null")) assertFalse(of(json).isAcceptable, json)
        assertFalse(JsonField.of("{}").isAcceptable)
        assertTrue(JsonField.of(mapOf("a" to listOf(1, 2.5, "x", null))).isAcceptable)
        assertFailsWith<IllegalArgumentException> { JsonField.parse("[1]") }
        assertFailsWith<IllegalArgumentException> { JsonField.parse("{") }
        assertFailsWith<IllegalArgumentException> { JsonField.parse("{} {}") }
    }

    @Test
    fun `it nests at most 32 deep`() {
        fun nested(arrays: Int) = """{"a":${"[".repeat(arrays)}${"]".repeat(arrays)}}"""
        assertTrue(of(nested(31)).isAcceptable)
        assertFalse(of(nested(32)).isAcceptable)
    }

    @Test
    fun `what a database cannot keep is refused`() {
        assertFalse(JsonField.of(mapOf("a" to "x\u0000")).isAcceptable)
        assertFalse(JsonField.of(mapOf("a\u0000" to 1)).isAcceptable)
        assertFalse(JsonField.of(mapOf("a" to "\uD800")).isAcceptable)
        assertFalse(JsonField.of(mapOf("a" to Double.POSITIVE_INFINITY)).isAcceptable)
        assertFalse(of("""{"a":1e400}""").isAcceptable)
    }

    @Test
    fun `check names what is wrong`() {
        val pointer = ProblemLocation.Pointer("/attributes")
        val invalid = of("[]").check("/attributes")!!
        assertEquals(PlatformErrors.Items.INVALID, invalid.code)
        assertEquals(pointer, invalid.location)
        val long = JsonField.of(mapOf("a" to "xx"))
        assertNull(long.check("/attributes", 10))
        val tooLong = long.check("/attributes", 9)!!
        assertEquals(PlatformErrors.Items.TOO_LONG, tooLong.code)
        assertEquals(mapOf<String, Any?>("maxLength" to 9), tooLong.arguments)
    }

    @Test
    fun `a mapper reads any value and writes the object`() {
        assertFalse(mapper.readValue("[1]", JsonField::class.java).isAcceptable)
        assertEquals("""{"a":1}""", mapper.writeValueAsString(mapper.readValue("""{ "a": 1 }""", JsonField::class.java)))
    }

    @Test
    fun `a change set records the value whole and without its secret members`() {
        fun tree(value: JsonField?) = JsonNodeFactory.instance.objectNode().also { node -> node.set("attributes", value?.audited()) }
        val before = JsonField.parse("""{"colour":"red","apiToken":"a","inner":[{"password":"p","n":1}]}""")
        val after = JsonField.parse("""{"colour":"blue","contentHash":"h","apiToken":"b"}""")
        val created = AuditChanges.between(null, tree(before)).single()
        assertEquals("/attributes", created.path)
        assertEquals("""{"colour":"red","inner":[{"n":1}]}""", created.toJson()["new"].toString())
        val changed = AuditChanges.between(tree(before), tree(after)).single()
        assertEquals("/attributes", changed.path)
        assertEquals("""{"colour":"red","inner":[{"n":1}]}""", changed.toJson()["old"].toString())
        assertEquals("""{"colour":"blue"}""", changed.toJson()["new"].toString())
        assertEquals(emptyList(), AuditChanges.between(tree(after), tree(JsonField.parse("""{"apiToken":"c","colour":"blue"}"""))))
        assertEquals("/attributes", AuditChanges.between(tree(before), tree(null)).single().path)
    }
}
