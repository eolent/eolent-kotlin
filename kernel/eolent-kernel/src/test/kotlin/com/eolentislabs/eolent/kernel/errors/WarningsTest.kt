package com.eolentislabs.eolent.kernel.errors

import com.eolentislabs.eolent.kernel.manifest.ManifestException
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WarningsTest {
    private val permission = """"permissions": [{ "name": "Shop.Orders.Confirm" }]"""

    private fun manifest(errors: String) =
        ManifestReader.read(
            """{ "manifestVersion": "0.2", "name": "shop", "version": "1.0.0", $permission, "errors": [$errors] }""",
            "test",
        )

    private val modules =
        ModuleSet.of(
            listOf(
                manifest(
                    """{ "code": "Shop.Order.Same", "status": 400, "warning": true, "permission": "Shop.Orders.Confirm" },
                    { "code": "Shop.Order.Large", "status": 400, "warning": true },
                    { "code": "Shop.Order.Wrong", "status": 400 }""",
                ),
            ),
        )

    private var allowed = true
    private val warnings = DeclaredWarnings(modules) { allowed }

    private fun ask(
        record: WarningRecord = WarningRecord.creating("1"),
        code: String = "Shop.Order.Same",
        vararg facts: Any?,
    ): List<ValidationItem> = mutableListOf<ValidationItem>().also { warnings.add(it, record, ErrorCode(code), facts.toList()) }

    private fun keyOf(
        record: WarningRecord = WarningRecord.creating("1"),
        vararg facts: Any?,
    ): String? = Confirmations.run(emptySet()) { ask(record, facts = facts).single().confirm }

    @Test
    fun `a key is the same for the same facts and differs with the rule, the facts and an existing record`() {
        val key = assertNotNull(keyOf(facts = arrayOf<Any?>("Ada", BigDecimal("10"))))
        assertTrue(key.length in 1..200 && key.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        // The new id of a create, and another scale of a number, change nothing.
        assertEquals(key, keyOf(WarningRecord.creating("2"), "Ada", BigDecimal("10.00")))
        assertNotEquals(key, keyOf(facts = arrayOf<Any?>("Bob", BigDecimal("10"))))
        assertNotEquals(key, keyOf(WarningRecord.existing("1"), "Ada", BigDecimal("10")))
        assertNotEquals(keyOf(WarningRecord.existing("1"), "Ada"), keyOf(WarningRecord.existing("2"), "Ada"))
        assertNotEquals(
            key,
            Confirmations.run(emptySet()) { ask(code = "Shop.Order.Large", facts = arrayOf<Any?>("Ada", 10)).single().confirm },
        )
    }

    @Test
    fun `the key sent passes its warning once for the audit entry`() {
        val key = assertNotNull(keyOf(facts = arrayOf<Any?>("Ada")))
        Confirmations.run(setOf(key)) {
            assertEquals(emptyList(), ask(facts = arrayOf<Any?>("Ada")))
            assertEquals(1, ask(facts = arrayOf<Any?>("Bob")).size)
            assertEquals(setOf("Shop.Order.Same"), Confirmations.take("1"))
            assertEquals(emptySet(), Confirmations.take("1"))
            ask(facts = arrayOf<Any?>("Ada"))
            Confirmations.forget()
            assertEquals(emptySet(), Confirmations.take("1"))
        }
    }

    @Test
    fun `without the permission, outside a call and in bulk there is no key`() {
        val key = assertNotNull(keyOf(facts = arrayOf<Any?>("Ada")))
        assertNull(ask(facts = arrayOf<Any?>("Ada")).single().confirm)
        Confirmations.run(setOf(key)) {
            Confirmations.without { assertNull(ask(facts = arrayOf<Any?>("Ada")).single().confirm) }
            allowed = false
            assertNull(ask(facts = arrayOf<Any?>("Ada")).single().confirm)
        }
    }

    @Test
    fun `only a declared warning is one`() {
        assertFailsWith<IllegalArgumentException> { ask(code = "Shop.Order.Wrong") }
        assertFailsWith<IllegalArgumentException> { ask(code = "Shop.Order.Unknown") }
    }

    @Test
    fun `the manifest of a warning is checked`() {
        fun refused(error: String) = assertFailsWith<ManifestException> { manifest(error) }.problems.joinToString()
        assertTrue("status" in refused("""{ "code": "Shop.Order.Same", "status": 409, "warning": true }"""))
        assertTrue("warning" in refused("""{ "code": "Shop.Order.Same", "status": 400, "permission": "Shop.Orders.Confirm" }"""))
        assertTrue(
            "Shop.Orders.Other" in
                refused("""{ "code": "Shop.Order.Same", "status": 400, "warning": true, "permission": "Shop.Orders.Other" }"""),
        )
    }

    @Test
    fun `the header is a list of keys and errors come before warnings where the list is cut`() {
        assertEquals(setOf("a", "b", "c"), Confirmations.parse(listOf(" a, b ,", "c")))
        val warning = ValidationItem(ErrorCode("Shop.Order.Large"), confirm = "key")
        val error = ValidationItem(ErrorCode("Shop.Order.Wrong"))
        val capped = ValidationException(List(ValidationException.MAX_ITEMS) { warning } + error)
        assertEquals(error, capped.items.first())
        assertEquals(ValidationException.MAX_ITEMS, capped.items.size)
    }
}
