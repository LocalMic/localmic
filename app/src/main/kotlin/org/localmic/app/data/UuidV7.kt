package org.localmic.app.data

import java.security.SecureRandom
import java.util.UUID

/**
 * RFC 9562 time-ordered UUIDv7 generator (`019363b4-7c10-7000-8a12-4f91a2c3d4e5`).
 *
 * Layout:
 * - Bits 0..47:  48-bit Unix epoch timestamp in milliseconds
 * - Bits 48..51: 4-bit version (`0b0111` = 7)
 * - Bits 52..63: 12-bit monotonic sub-millisecond sequence counter (`0..4095`)
 * - Bits 64..65: 2-bit RFC 9562 variant (`0b10`)
 * - Bits 66..127: 62 bits of cryptographic randomness
 *
 * Rapid calls within the same millisecond increment the 12-bit sequence counter
 * (carrying into `lastEpochMs + 1` on overflow) so generated strings sort strictly chronologically.
 */
object UuidV7 {
    private val lock = Any()
    private val random = SecureRandom()

    private var lastEpochMs: Long = -1L
    private var sequence: Int = 0

    fun generate(epochMs: Long = System.currentTimeMillis()): String {
        val effectiveMs: Long
        val seq: Int

        synchronized(lock) {
            when {
                epochMs > lastEpochMs -> {
                    lastEpochMs = epochMs
                    sequence = 0
                }

                epochMs == lastEpochMs || (lastEpochMs - epochMs) <= MAX_CLOCK_DRIFT_MS -> {
                    sequence += 1
                    if (sequence > MAX_SEQUENCE) {
                        lastEpochMs += 1L
                        sequence = 0
                    }
                }

                else -> {
                    // Explicit historical timestamp (e.g. deterministic backfill/test)
                    lastEpochMs = epochMs
                    sequence = 0
                }
            }
            effectiveMs = lastEpochMs
            seq = sequence
        }

        val randBytes = ByteArray(8)
        random.nextBytes(randBytes)
        var randomLong = 0L
        for (b in randBytes) {
            randomLong = (randomLong shl 8) or (b.toLong() and 0xFFL)
        }

        val mostSigBits = ((effectiveMs and TIMESTAMP_48_MASK) shl 16) or
            VERSION_7_BITS or
            (seq.toLong() and SEQUENCE_12_MASK)

        val leastSigBits = VARIANT_RFC9562_BITS or (randomLong and RANDOM_62_MASK)

        return UUID(mostSigBits, leastSigBits).toString()
    }

    private const val MAX_SEQUENCE = 0x0FFF
    private const val MAX_CLOCK_DRIFT_MS = 10_000L
    private const val TIMESTAMP_48_MASK = 0x0000_FFFF_FFFF_FFFFL
    private const val VERSION_7_BITS = 0x0000_0000_0000_7000L
    private const val SEQUENCE_12_MASK = 0x0000_0000_0000_0FFFL
    private const val VARIANT_RFC9562_BITS = Long.MIN_VALUE // 0x8000_0000_0000_0000L (0b10...)
    private const val RANDOM_62_MASK = 0x3FFF_FFFF_FFFF_FFFFL
}
