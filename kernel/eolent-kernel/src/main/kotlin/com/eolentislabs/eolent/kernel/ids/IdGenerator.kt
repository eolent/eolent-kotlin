package com.eolentislabs.eolent.kernel.ids

import java.security.SecureRandom
import java.time.Clock
import java.util.UUID

/** Creates entity ids. Entities get their id when they are created, not from the database. */
public fun interface IdGenerator {
    public fun next(): UUID
}

/**
 * RFC 9562 UUIDv7: 48 bits of Unix milliseconds, version 7, variant 2, then random bits. Ids from one generator are
 * strictly increasing, also within one millisecond and when the clock steps back: the next id is then the previous
 * one plus one in its random part. Sorting by id sorts by creation time, which keeps primary-key indexes
 * append-only on PostgreSQL and on MySQL (`BINARY(16)`).
 */
public class UuidV7Generator(
    private val clock: Clock = Clock.systemUTC(),
) : IdGenerator {
    private val random = SecureRandom()
    private var lastMsb = 0L
    private var lastLsb = 0L

    @Synchronized
    override fun next(): UUID {
        val millis = clock.millis()
        var msb = (millis shl 16) or 0x7000L or (random.nextInt(0x1000).toLong())
        var lsb = (random.nextLong() and 0x3FFFFFFFFFFFFFFFL) or Long.MIN_VALUE // variant 10
        if (compareUnsigned(msb, lsb, lastMsb, lastLsb) <= 0) {
            // Same millisecond (or the clock went back): continue from the last id.
            msb = lastMsb
            lsb = lastLsb + 1
            if ((lsb and 0x3FFFFFFFFFFFFFFFL) == 0L) {
                // The 62 random bits of the low half overflowed: carry into rand_a.
                lsb = Long.MIN_VALUE
                msb += 1
                check((msb and 0xF000L) == 0x7000L) { "UUIDv7 sequence exhausted within one millisecond" }
            }
        }
        lastMsb = msb
        lastLsb = lsb
        return UUID(msb, lsb)
    }

    private fun compareUnsigned(
        msbA: Long,
        lsbA: Long,
        msbB: Long,
        lsbB: Long,
    ): Int {
        val high = java.lang.Long.compareUnsigned(msbA, msbB)
        return if (high != 0) high else java.lang.Long.compareUnsigned(lsbA, lsbB)
    }
}
