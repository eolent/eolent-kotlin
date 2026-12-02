package com.eolentislabs.eolent.kernel.versioning

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VersioningTest {
    private fun v(text: String) = SemanticVersion.parse(text)

    @Test
    fun `precedence follows SemVer section 11`() {
        // The example list of SemVer 2.0.0 section 11, in ascending order.
        val ordered =
            listOf(
                "1.0.0-alpha",
                "1.0.0-alpha.1",
                "1.0.0-alpha.beta",
                "1.0.0-beta",
                "1.0.0-beta.2",
                "1.0.0-beta.11",
                "1.0.0-rc.1",
                "1.0.0",
                "1.0.1",
                "1.1.0",
                "2.0.0",
                "10.0.0",
            ).map(::v)
        assertEquals(ordered, ordered.shuffled(kotlin.random.Random(7)).sorted())
    }

    @Test
    fun `build metadata is kept but does not count`() {
        val built = v("1.0.0+build.5")
        assertEquals("build.5", built.build)
        assertEquals(v("1.0.0"), built)
        assertEquals(v("1.0.0").hashCode(), built.hashCode())
        assertEquals("1.0.0-rc.1+sha.abc", v("1.0.0-rc.1+sha.abc").toString())
        assertNotEquals(v("1.0.0-rc.1"), v("1.0.0"))
    }

    @Test
    fun `what is not a version is refused`() {
        listOf("1.0", "01.0.0", "1.0.0-", "1.0.0-01", "v1.0.0", "1.0.0+", "99999999999999999999.0.0").forEach {
            assertNull(SemanticVersion.parseOrNull(it), it)
        }
        assertFailsWith<IllegalArgumentException> { v("1") }
    }

    @Test
    fun `a range is comparators joined by spaces, alternatives by bars`() {
        val range = VersionRange.parse(">=1.0.0 <2.0.0")
        assertTrue(range.isSatisfiedBy(v("1.0.0")))
        assertTrue(range.isSatisfiedBy(v("1.9.9")))
        assertFalse(range.isSatisfiedBy(v("2.0.0")))
        assertFalse(range.isSatisfiedBy(v("0.9.0")))
        assertFalse(range.hasPreReleaseBound)

        val either = VersionRange.parse("1.2.3 || >2.0.0 <=3.0.0")
        assertTrue(either.isSatisfiedBy(v("1.2.3")))
        assertTrue(either.isSatisfiedBy(v("3.0.0")))
        assertFalse(either.isSatisfiedBy(v("2.0.0")))
        assertTrue(VersionRange.parse("=1.2.3").isSatisfiedBy(v("1.2.3+meta")))
    }

    @Test
    fun `pre-releases match by plain precedence`() {
        // Between the bounds by precedence, so inside the range: the same as eolent-dotnet.
        assertTrue(VersionRange.parse(">=1.0.0 <2.0.0").isSatisfiedBy(v("1.5.0-beta.1")))
        assertTrue(VersionRange.parse(">=1.0.0 <2.0.0").isSatisfiedBy(v("2.0.0-rc.1")))
        // Below 0.1.0, so outside unless the lower bound is itself a pre-release.
        assertFalse(VersionRange.parse(">=0.1.0 <1.0.0").isSatisfiedBy(v("0.1.0-alpha.1")))
        val range = VersionRange.parse(">=0.1.0-alpha.0 <1.0.0")
        assertTrue(range.hasPreReleaseBound)
        assertTrue(range.isSatisfiedBy(v("0.1.0-alpha.1")))
    }

    @Test
    fun `what is not a range is refused`() {
        listOf("", "  ", "^1.0.0", "~1.0.0", ">=1.0", "1.0.0 ||", ">= 1.0.0", "1.x").forEach {
            assertNull(VersionRange.parseOrNull(it), "<$it>")
        }
    }
}
