package com.eolentislabs.eolent.kernel.idempotency

import com.eolentislabs.eolent.kernel.numbering.SequenceKeys
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IdempotencyTest {
    private fun hash(
        method: String = "POST",
        path: String = "/api/v1/orders",
        query: String? = null,
        body: String = """{"a":1}""",
    ) = IdempotencyKeys.requestHash(method, path, query, body.toByteArray())

    @Test
    fun `the request hash is stable and tells requests apart`() {
        assertEquals(hash(), hash(method = "post"))
        assertEquals(64, hash().length)
        assertNotEquals(hash(), hash(body = """{"a":2}"""))
        assertNotEquals(hash(), hash(query = "x=1"))
        assertNotEquals(hash(path = "/a", query = "b"), hash(path = "/ab", query = null), "parts cannot run into each other")
    }

    @Test
    fun `a key is visible ASCII of at most 255 characters`() {
        assertTrue(IdempotencyKeys.isValidKey("0192f1c2-7d4e-7a3b"))
        assertTrue(IdempotencyKeys.isValidKey("k".repeat(255)))
        assertFalse(IdempotencyKeys.isValidKey("k".repeat(256)))
        assertFalse(IdempotencyKeys.isValidKey(""))
        assertFalse(IdempotencyKeys.isValidKey("a b"))
    }

    @Test
    fun `only a successful response within the size limit is stored, and its body is a copy`() {
        val body = byteArrayOf(1, 2)
        val response = IdempotencyResponse(201, "application/json", "/api/v1/orders/1", "\"v1\"", body)
        body[0] = 9
        assertContentEquals(byteArrayOf(1, 2), response.body)
        assertFailsWith<IllegalArgumentException> { IdempotencyResponse(422, null, null, null, ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> {
            IdempotencyResponse(200, null, null, null, ByteArray(IdempotencyLimits.MAX_STORED_BODY_BYTES + 1))
        }
        assertFailsWith<IllegalArgumentException> {
            IdempotencyResponse(201, null, "/" + "x".repeat(IdempotencyLimits.MAX_HEADER_LENGTH), null, ByteArray(0))
        }
        // The caller asks first, so nothing throws after the work is committed.
        assertTrue(IdempotencyResponse.isStorable(201, "application/json", "/a", "\"v1\"", 10))
        assertFalse(IdempotencyResponse.isStorable(201, null, null, "x".repeat(IdempotencyLimits.MAX_HEADER_LENGTH + 1), 0))
        assertFalse(IdempotencyResponse.isStorable(201, null, null, null, IdempotencyLimits.MAX_STORED_BODY_BYTES + 1))
        assertFalse(IdempotencyResponse.isStorable(409, null, null, null, 0))
    }

    @Test
    fun `a sequence key is lowercase and compares alike on every database`() {
        assertTrue(SequenceKeys.isValid("invoicing.invoice:0192f1c2-7d4e:2026"))
        assertFalse(SequenceKeys.isValid("Invoicing.invoice"))
        assertFalse(SequenceKeys.isValid("a b"))
        assertFalse(SequenceKeys.isValid("a".repeat(201)))
        assertFailsWith<IllegalArgumentException> { SequenceKeys.requireValid("") }
    }
}
