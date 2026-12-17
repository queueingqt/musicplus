package com.musicplus.app.data.curation

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Integrated loudness by ITU-R BS.1770-4 (the measure EBU R128 uses): K-weighting, 400 ms blocks every 100 ms, an absolute gate at
 * -70 LKFS and a relative gate 10 LU under the gated mean. Streaming and constant-memory: PCM goes in in any chunk size, so a whole
 * song is measured without being held. Stereo is summed with channel weight 1.0; more than two channels are ignored beyond the first two.
 *
 * Checked against `ffmpeg ebur128` and pyloudnorm on synthetic signals and 55 real songs (largest difference 0.054 LU), and the
 * streaming result equals the batch one exactly (see `design-2026-12-17/REPORT.md`, 3.2).
 */
class LoudnessMeter(sampleRate: Int, channels: Int) {
    private val nch = channels.coerceIn(1, 2)
    private val subLen = (0.1 * sampleRate).roundToInt()
    private val shelf: DoubleArray
    private val highPass: DoubleArray
    // Per channel: x1, x2, y1, y2 of the shelf, then of the high-pass.
    private val state = Array(nch) { DoubleArray(8) }
    private var acc = 0.0
    private var inSub = 0
    private val subs = ArrayList<Double>()

    init {
        val c = kWeighting(sampleRate.toDouble())
        shelf = c[0]
        highPass = c[1]
    }

    /** Feed [frames] frames of interleaved PCM in [-1, 1] with [chans] channels per frame. */
    fun push(interleaved: FloatArray, chans: Int, frames: Int) {
        for (f in 0 until frames) {
            for (c in 0 until nch) {
                val x = interleaved[f * chans + c].toDouble()
                val s = state[c]
                val y = shelf[0] * x + shelf[1] * s[0] + shelf[2] * s[1] - shelf[3] * s[2] - shelf[4] * s[3]
                s[1] = s[0]; s[0] = x; s[3] = s[2]; s[2] = y
                val z = highPass[0] * y + highPass[1] * s[4] + highPass[2] * s[5] - highPass[3] * s[6] - highPass[4] * s[7]
                s[5] = s[4]; s[4] = y; s[7] = s[6]; s[6] = z
                acc += z * z
            }
            if (++inSub == subLen) {
                subs.add(acc / subLen)
                acc = 0.0
                inSub = 0
            }
        }
    }

    /** Integrated loudness in LUFS of everything pushed so far; null when there was less than 0.4 s or it was all silence. */
    fun lufs(): Double? {
        val blocks = subs.size - 3
        if (blocks <= 0) return null
        val p = DoubleArray(blocks) { (subs[it] + subs[it + 1] + subs[it + 2] + subs[it + 3]) / 4.0 }
        return integrated(p)
    }

    companion object {
        private fun lk(z: Double) = -0.691 + 10.0 * log10(z)

        /** The two-stage K-weighting filter, as [shelf, highPass] of (b0, b1, b2, a1, a2), for [fs]. */
        internal fun kWeighting(fs: Double): Array<DoubleArray> {
            var f0 = 1681.974450955533
            val g = 3.999843853973347
            var q = 0.7071752369554196
            var k = tan(PI * f0 / fs)
            val vh = 10.0.pow(g / 20.0)
            val vb = vh.pow(0.4996667741545416)
            var a0 = 1.0 + k / q + k * k
            val shelf = doubleArrayOf(
                (vh + vb * k / q + k * k) / a0, 2.0 * (k * k - vh) / a0, (vh - vb * k / q + k * k) / a0,
                2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0,
            )
            f0 = 38.13547087602444
            q = 0.5003270373238773
            k = tan(PI * f0 / fs)
            a0 = 1.0 + k / q + k * k
            val hp = doubleArrayOf(1.0, -2.0, 1.0, 2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0)
            return arrayOf(shelf, hp)
        }

        /** Gated mean of 400 ms block powers. */
        internal fun integrated(p: DoubleArray): Double? {
            var sum = 0.0
            var n = 0
            for (z in p) if (z > 0 && lk(z) > -70.0) { sum += z; n++ }
            if (n == 0) return null
            val gate = lk(sum / n) - 10.0
            sum = 0.0; n = 0
            for (z in p) if (z > 0 && lk(z) > -70.0 && lk(z) > gate) { sum += z; n++ }
            return if (n == 0) null else lk(sum / n)
        }
    }
}
