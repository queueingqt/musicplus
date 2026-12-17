package com.musicplus.app.data.curation

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoudnessMeterTest {
    private fun sine(sr: Int, seconds: Int, amp: Double, hz: Double = 997.0, channels: Int = 2): FloatArray {
        val n = sr * seconds
        val out = FloatArray(n * channels)
        for (i in 0 until n) for (c in 0 until channels) out[i * channels + c] = (amp * sin(2 * PI * hz * i / sr)).toFloat()
        return out
    }

    private fun measure(x: FloatArray, sr: Int, channels: Int, chunk: Int = 4096): Double? {
        val m = LoudnessMeter(sr, channels)
        var f = 0
        val frames = x.size / channels
        while (f < frames) {
            val n = minOf(chunk, frames - f)
            m.push(x.copyOfRange(f * channels, (f + n) * channels), channels, n)
            f += n
        }
        return m.lufs()
    }

    // Reference values from pyloudnorm (BS.1770-4) on the same signals: -20.0421, -26.0627, and -20.2649 for the gated one.
    @Test fun `a stereo 997 Hz sine of amplitude 0,1 reads as pyloudnorm reads it`() {
        assertEquals(-20.042, measure(sine(44100, 6, 0.1), 44100, 2)!!, 0.05)
    }

    @Test fun `half the amplitude is six decibels lower`() {
        assertEquals(-26.063, measure(sine(44100, 6, 0.05), 44100, 2)!!, 0.05)
    }

    @Test fun `quiet passages under the relative gate do not drag the result down`() {
        val x = sine(44100, 6, 0.1)
        for (i in 44100 * 3 * 2 until x.size) x[i] *= 0.001f
        assertEquals(-20.265, measure(x, 44100, 2)!!, 0.05)
    }

    @Test fun `the result does not depend on how the audio is chunked`() {
        val rnd = Random(3)
        val x = FloatArray(44100 * 8 * 2) { (rnd.nextDouble() * 2 - 1).toFloat() * 0.2f }
        val a = measure(x, 44100, 2, chunk = 4096)!!
        val b = measure(x, 44100, 2, chunk = 777)!!
        val c = measure(x, 44100, 2, chunk = 44100 * 8)!!
        assertEquals(a, b, 1e-9)
        assertEquals(a, c, 1e-9)
    }

    @Test fun `silence and under four tenths of a second give nothing`() {
        assertNull(measure(FloatArray(44100 * 5 * 2), 44100, 2))
        assertNull(measure(sine(44100, 0, 0.1).let { FloatArray(10 * 2) }, 44100, 2))
    }

    @Test fun `mono counts as one channel and 48 kHz works`() {
        val stereo = measure(sine(48000, 6, 0.1, channels = 2), 48000, 2)!!
        val mono = measure(sine(48000, 6, 0.1, channels = 1), 48000, 1)!!
        // Two equal channels sum to twice the power of one: 3.01 LU.
        assertEquals(3.01, stereo - mono, 0.05)
    }

    @Test fun `energy index is higher for a loud busy bright song than a quiet calm dark one`() {
        val calm = SongAnalysis(lufs = -28.0, onsetMean = 0.10, centroidHz = 800.0, crestDb = 20.0)
        val busy = SongAnalysis(lufs = -9.0, onsetMean = 0.18, centroidHz = 1900.0, crestDb = 10.0)
        assertTrue(EnergyIndex.of(busy) - EnergyIndex.of(calm) > 1.5)
        assertTrue(abs(EnergyIndex.of(SongAnalysis(-19.05, 0.138, 1266.0, 15.03))) < 0.05)
    }

    @Test fun `features of noise are brighter than features of a low sine`() {
        fun run(gen: (Int) -> Float): Triple<Double, Double, Double> {
            val acc = FeatureAccumulator(44100)
            val x = FloatArray(44100 * 6) { gen(it) }
            acc.push(x, 1, x.size)
            return assertNotNull(acc.result())
        }
        val rnd = Random(1)
        val noise = run { (rnd.nextDouble() * 2 - 1).toFloat() * 0.3f }
        val low = run { (0.3 * sin(2 * PI * 150.0 * it / 44100)).toFloat() }
        assertTrue(noise.second > low.second * 3, "centroid noise ${noise.second} vs sine ${low.second}")
        assertTrue(low.third < noise.third + 10 && low.third > 2.5, "a sine's crest factor is about 3 dB, got ${low.third}")
    }
}
