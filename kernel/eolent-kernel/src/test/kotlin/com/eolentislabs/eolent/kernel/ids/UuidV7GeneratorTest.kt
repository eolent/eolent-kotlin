package com.eolentislabs.eolent.kernel.ids

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UuidV7GeneratorTest {
    private class SettableClock(
        var now: Long,
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }

    private fun unsignedOrder(
        a: UUID,
        b: UUID,
    ): Int {
        val h = java.lang.Long.compareUnsigned(a.mostSignificantBits, b.mostSignificantBits)
        return if (h != 0) h else java.lang.Long.compareUnsigned(a.leastSignificantBits, b.leastSignificantBits)
    }

    @Test
    fun `ids are version 7, variant 2, and carry the millisecond`() {
        val clock = SettableClock(1_700_000_000_123L)
        val id = UuidV7Generator(clock).next()
        assertEquals(7, id.version())
        assertEquals(2, id.variant())
        assertEquals(1_700_000_000_123L, id.mostSignificantBits ushr 16)
    }

    @Test
    fun `ids strictly increase within a millisecond and when the clock steps back`() {
        val clock = SettableClock(1_700_000_000_000L)
        val gen = UuidV7Generator(clock)
        val ids = mutableListOf<UUID>()
        repeat(10_000) { ids += gen.next() }
        clock.now -= 5_000
        repeat(100) { ids += gen.next() }
        clock.now += 10_000
        repeat(100) { ids += gen.next() }
        for (i in 1 until ids.size) assertTrue(unsignedOrder(ids[i - 1], ids[i]) < 0, "not increasing at $i")
        assertTrue(ids.all { it.version() == 7 && it.variant() == 2 })
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `the byte order (as stored in BINARY(16)) is the time order`() {
        val clock = SettableClock(1_700_000_000_000L)
        val gen = UuidV7Generator(clock)
        // Several ids per millisecond, then the clock stepping back: the counter paths must keep byte order too.
        val ids =
            (0 until 50).flatMap {
                clock.now += if (it == 25) -3 else 1
                List(5) { gen.next() }
            }

        fun bytes(u: UUID) =
            java.nio.ByteBuffer
                .allocate(16)
                .putLong(u.mostSignificantBits)
                .putLong(u.leastSignificantBits)
                .array()
        val sortedByBytes = ids.sortedWith { a, b -> java.util.Arrays.compareUnsigned(bytes(a), bytes(b)) }
        assertEquals(ids, sortedByBytes)
    }
}
