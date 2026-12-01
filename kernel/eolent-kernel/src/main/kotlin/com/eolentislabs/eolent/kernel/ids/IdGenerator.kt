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
        var msb = (millis shl TIMESTAMP_SHIFT) or VERSION_7 or (random.nextInt(RAND_A_BOUND).toLong())
        var lsb = (random.nextLong() and RAND_B_MASK) or VARIANT_2
        if (compareUnsigned(msb, lsb, lastMsb, lastLsb) <= 0) {
            // Same millisecond (or the clock went back): continue from the last id.
            msb = lastMsb
            lsb = lastLsb + 1
            if ((lsb and RAND_B_MASK) == 0L) {
                // The 62 random bits of the low half overflowed: carry into rand_a.
                lsb = VARIANT_2
                msb += 1
                check((msb and VERSION_MASK) == VERSION_7) { "UUIDv7 sequence exhausted within one millisecond" }
            }
        }
        lastMsb = msb
        lastLsb = lsb
        return UUID(msb, lsb)
    }

    private companion object {
        /** The 48-bit millisecond timestamp takes the top of the high half. */
        const val TIMESTAMP_SHIFT = 16

        /** Version bits `0111` of the high half. */
        const val VERSION_7 = 0x7000L
        const val VERSION_MASK = 0xF000L

        /** rand_a: the 12 bits after the version. */
        const val RAND_A_BOUND = 0x1000

        /** Variant bits `10` at the top of the low half; the 62 bits below are rand_b. */
        const val VARIANT_2 = Long.MIN_VALUE
        const val RAND_B_MASK = 0x3FFFFFFFFFFFFFFFL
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
