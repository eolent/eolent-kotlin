package com.eolentislabs.eolent.kernel.lines

import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.manifest.ManifestException
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LinesTest {
    private class Line(
        override val id: UUID = UUID.randomUUID(),
    ) : RecordLine {
        override val recordId: UUID = UUID.randomUUID()
        override var position: Int = 0
    }

    private data class Input(
        val id: String?,
        val code: String? = null,
    )

    private fun manifest(entities: String) =
        """{ "manifestVersion": "0.2", "name": "sales", "version": "0.1.0", "entities": [ $entities ] }"""

    private fun shown(errors: List<ValidationItem>) = errors.map { "${it.code.value} ${(it.location as ProblemLocation.Pointer).pointer}" }

    @Test
    fun `a manifest names the parent of the lines`() {
        val read = ManifestReader.read(manifest("""{ "name": "Order" }, { "name": "OrderLine", "linesOf": "Sales.Order" }"""), "sales")
        assertEquals("Sales.Order", read.entities[1].linesOf)
    }

    @Test
    fun `a manifest that breaks a rule of lines is refused`() {
        val order = """{ "name": "Order" }, """
        val line = """{ "name": "OrderLine", "linesOf": "Sales.Order" }"""
        val cases =
            listOf(
                line to "must name an entity of this module",
                """{ "name": "OrderLine", "linesOf": "Sales.OrderLine" }""" to "cannot be its own lines",
                order + line + """, { "name": "Note", "linesOf": "Sales.OrderLine" }""" to "lines have no lines",
                order + line + """, { "name": "Note", "linesOf": "Sales.Order" }""" to "has two lines entities",
                order + """{ "name": "OrderLine", "linesOf": "Sales.Order", "tenancy": "none" }""" to "tenancy of its parent",
                order + """{ "name": "OrderLine", "linesOf": "Sales.Order", "softDelete": true }""" to "/entities/1/softDelete",
            )
        for ((entities, problem) in cases) {
            val refused = assertFailsWith<ManifestException> { ManifestReader.read(manifest(entities), "sales") }
            assertContains(refused.message.orEmpty(), problem)
        }
    }

    @Test
    fun `a sent set keeps the named lines, adds the others and removes the rest`() {
        val kept = Line()
        val removed = Line()
        val errors = mutableListOf<ValidationItem>()
        val set = RecordLines.match(listOf(kept, removed), listOf(Input(null), Input(kept.id.toString())), { it.id }, errors)
        assertEquals(emptyList(), errors)
        assertEquals(listOf(null, kept), set.sent.map { it.line })
        assertEquals(listOf(removed), set.removed)
    }

    @Test
    fun `an id of no line and an id sent twice are named at their lines`() {
        val own = Line()
        val errors = mutableListOf<ValidationItem>()
        val sent = listOf(Input(UUID.randomUUID().toString()), Input(own.id.toString()), Input(own.id.toString()), null)
        RecordLines.match(listOf(own), sent, { it.id }, errors)
        assertEquals(
            listOf(
                "Eolent.Validation.UnknownValue /lines/0/id",
                "Eolent.Validation.Duplicate /lines/1/id",
                "Eolent.Validation.Duplicate /lines/2/id",
            ),
            shown(errors),
        )
    }

    @Test
    fun `a value that two lines of the set would have is named at each`() {
        val errors = mutableListOf<ValidationItem>()
        val sent = listOf(Input(null, "a"), null, Input(null, "b"), Input(null, "a"), Input(null), Input(null))
        RecordLines.unique(sent, { it.code }, "code", errors)
        assertEquals(listOf("/lines/0/code", "/lines/3/code"), errors.map { (it.location as ProblemLocation.Pointer).pointer })
    }

    @Test
    fun `the limit is one to the highest and refuses one line more`() {
        LineLimit(3).check(3)
        val refused = assertFailsWith<ValidationException> { LineLimit(3).check(4) }
        assertEquals("/lines", (refused.items.single().location as ProblemLocation.Pointer).pointer)
        assertFailsWith<IllegalArgumentException> { LineLimit(0) }
        assertFailsWith<IllegalArgumentException> { LineLimit(LineLimit.HIGHEST + 1) }
    }
}
