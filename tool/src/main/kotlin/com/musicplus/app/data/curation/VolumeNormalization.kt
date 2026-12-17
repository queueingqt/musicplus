package com.musicplus.app.data.curation

import kotlin.math.pow

/**
 * Per-song volume so the songs of a queue sit near one loudness. The player can only turn a song DOWN (the SDK's `volume` is clamped to
 * 0..1 and does not touch the phone's volume), so a song quieter than the [TARGET_LUFS] plays at full level and is never boosted: a more
 * even library is therefore also a quieter one. A song of unknown loudness plays unchanged.
 *
 * -16 LUFS is inside EBU R128 s2's -20..-16 streaming range (REPORT.md 3.7): it turned down about half of a test library by about 3 dB
 * and left a 5.3 LU spread; -20 evens it to 1.3 LU but turns down 82% of songs by about 5 dB.
 */
object VolumeNormalization {
    const val TARGET_LUFS = -16.0

    /** The player volume (0..1) for a song measured at [lufs]; 1 for an unmeasured one. */
    fun volumeFor(lufs: Double?, targetLufs: Double = TARGET_LUFS): Float {
        if (lufs == null || lufs.isNaN() || lufs.isInfinite()) return 1f
        val gainDb = (targetLufs - lufs).coerceAtMost(0.0)
        return 10.0.pow(gainDb / 20.0).toFloat().coerceIn(0f, 1f)
    }
}
