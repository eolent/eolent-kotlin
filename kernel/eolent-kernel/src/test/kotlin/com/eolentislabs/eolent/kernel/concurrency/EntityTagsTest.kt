package com.eolentislabs.eolent.kernel.concurrency

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EntityTagsTest {
    @Test
    fun `a version is visible ASCII without a double quote, and its ETag is strong`() {
        assertTrue(EntityTags.isValidVersion("0192f1c2-7"))
        assertFalse(EntityTags.isValidVersion(""))
        assertFalse(EntityTags.isValidVersion("a b"))
        assertFalse(EntityTags.isValidVersion("a\"b"))
        assertFalse(EntityTags.isValidVersion("č"))
        assertEquals("\"v1\"", EntityTags.etag("v1"))
        assertFailsWith<IllegalArgumentException> { EntityTags.etag("a b") }
    }

    @Test
    fun `If-Match matches the version as a strong tag, in a list, or with a star`() {
        assertTrue(EntityTags.matches("\"v1\"", "v1"))
        assertTrue(EntityTags.matches(" \"v0\" , \"v1\" ", "v1"))
        assertTrue(EntityTags.matches("*", "v1"))
        assertTrue(EntityTags.matches("\"a,b\"", "a,b"), "a comma inside a tag is part of it")
        assertFalse(EntityTags.matches("W/\"v1\"", "v1"), "a weak tag never matches")
        assertFalse(EntityTags.matches("\"v2\"", "v1"))
        assertFalse(EntityTags.matches("v1", "v1"), "a tag is quoted")
        assertFalse(EntityTags.matches("\"v1\" \"v2\"", "v1"), "tags are separated by commas")
        assertFalse(EntityTags.matches("\"v1", "v1"))
    }

    @Test
    fun `a missing If-Match is 428 and a stale one 412`() {
        assertEquals(
            PlatformErrors.PRECONDITION_REQUIRED,
            assertFailsWith<PlatformException> { EntityTags.checkIfMatch(null, "v1") }.type,
        )
        assertEquals(
            PlatformErrors.PRECONDITION_REQUIRED,
            assertFailsWith<PlatformException> { EntityTags.checkIfMatch(" ", "v1") }.type,
        )
        assertEquals(
            PlatformErrors.PRECONDITION_FAILED,
            assertFailsWith<PlatformException> { EntityTags.checkIfMatch("\"v0\"", "v1") }.type,
        )
        EntityTags.checkIfMatch("\"v1\"", "v1")
    }
}
