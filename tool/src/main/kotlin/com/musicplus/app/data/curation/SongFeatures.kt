package com.musicplus.app.data.curation

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** What the audio of one song measured: integrated loudness and the three features the energy index is made from. */
data class SongAnalysis(
    val lufs: Double,
    /** Mean onset strength (log-band spectral flux): how busy the rhythm is. */
    val onsetMean: Double,
    val centroidHz: Double,
    /** Peak minus RMS of the mono mix, dB: low for heavily compressed masters. */
    val crestDb: Double,
)

/**
 * The "energy" of a song as one number, from [SongAnalysis]: the mean of four z-scores (onset activity, spectral centroid, loudness, and
 * minus crest factor) against fixed reference statistics. Higher is more energetic; the scale is the one the step sizes in [Vibe] are in
 * (0 is an average song of the 349-clip reference set, whose spread is about 0.67).
 *
 * Why not tempo: on that set BPM alone separated electronic from classical at AUC 0.37 (the wrong way round, tempo-octave errors),
 * while this composite gave 0.99. The reference set was 30 s clips of 6 genre groups, labelled by hand, so the statistics are a
 * starting point and not a universal calibration.
 */
object EnergyIndex {
    private val MEAN = doubleArrayOf(0.13824527220630378, 1266.1827985673353, -19.054575931232076, 15.031408309455596)
    private val SD = doubleArrayOf(0.025704817912103266, 318.0773195148365, 5.5804871953557615, 2.2255453724622143)

    fun of(a: SongAnalysis): Double {
        val z0 = (a.onsetMean - MEAN[0]) / SD[0]
        val z1 = (a.centroidHz - MEAN[1]) / SD[1]
        val z2 = (a.lufs - MEAN[2]) / SD[2]
        val z3 = -(a.crestDb - MEAN[3]) / SD[3]
        return (z0 + z1 + z2 + z3) / 4.0
    }
}

/**
 * Collects onset strength, spectral centroid and crest factor over one or more windows of a song. PCM goes in interleaved in any chunk
 * size; it is mixed to mono and decimated to about 11 kHz first. A window is a separate stretch of the song: [endWindow] drops the
 * half-built analysis frame so no frame (and no onset) straddles the gap between two windows.
 */
class FeatureAccumulator(sampleRate: Int) {
    private val dec = max(1, sampleRate / 11025)
    private val fsd = sampleRate.toDouble() / dec

    private val frame = FloatArray(NFFT)
    private var filled = 0
    private val re = DoubleArray(NFFT)
    private val im = DoubleArray(NFFT)
    private var prev = DoubleArray(BANDS)
    private var cur = DoubleArray(BANDS)
    private var havePrev = false
    private val edges: IntArray

    // Box-average decimation state.
    private var decSum = 0.0
    private var decN = 0

    private var onsetSum = 0.0
    private var onsetN = 0
    private var centroidSum = 0.0
    private var centroidN = 0
    private var sq = 0.0
    private var nSamples = 0L
    private var peak = 0.0

    init {
        val fmax = min(5000.0, fsd / 2 - 1)
        edges = IntArray(BANDS + 1) { b -> (40.0 * (fmax / 40.0).pow(b.toDouble() / BANDS) * NFFT / fsd).roundToInt() }
        for (b in 1..BANDS) if (edges[b] <= edges[b - 1]) edges[b] = edges[b - 1] + 1
    }

    fun push(interleaved: FloatArray, chans: Int, frames: Int) {
        for (f in 0 until frames) {
            var v = 0.0
            for (c in 0 until chans) v += interleaved[f * chans + c]
            decSum += v / chans
            if (++decN == dec) {
                addMono((decSum / dec).toFloat())
                decSum = 0.0
                decN = 0
            }
        }
    }

    private fun addMono(m: Float) {
        sq += m.toDouble() * m
        nSamples++
        peak = max(peak, kotlin.math.abs(m.toDouble()))
        frame[filled++] = m
        if (filled == NFFT) {
            analyseFrame()
            System.arraycopy(frame, HOP, frame, 0, NFFT - HOP)
            filled = NFFT - HOP
        }
    }

    /** The next samples are from another part of the song. */
    fun endWindow() {
        filled = 0
        decSum = 0.0
        decN = 0
        havePrev = false
    }

    private fun analyseFrame() {
        for (i in 0 until NFFT) { re[i] = frame[i] * HANN[i]; im[i] = 0.0 }
        fft(re, im)
        for (b in 0 until BANDS) {
            var e = 0.0
            for (k in edges[b] until min(edges[b + 1], NFFT / 2)) e += re[k] * re[k] + im[k] * im[k]
            cur[b] = log10(1e-6 + e)
        }
        if (havePrev) {
            var flux = 0.0
            for (b in 0 until BANDS) flux += max(0.0, cur[b] - prev[b])
            onsetSum += flux / BANDS
            onsetN++
        }
        var cn = 0.0
        var cd = 0.0
        for (k in 1 until NFFT / 2) {
            val mag = sqrt(re[k] * re[k] + im[k] * im[k])
            cn += k * fsd / NFFT * mag
            cd += mag
        }
        if (cd > 1e-9) { centroidSum += cn / cd; centroidN++ }
        val t = prev; prev = cur; cur = t
        havePrev = true
    }

    /** Onset activity, centroid and crest, or null when too little audio went in to say (under about 4 s). */
    fun result(): Triple<Double, Double, Double>? {
        if (onsetN < MIN_FRAMES || centroidN < MIN_FRAMES || nSamples == 0L) return null
        val rmsDb = 10 * log10(sq / nSamples + 1e-12)
        val crest = 20 * log10(peak + 1e-9) - rmsDb
        return Triple(onsetSum / onsetN, centroidSum / centroidN, crest)
    }

    companion object {
        const val NFFT = 1024
        const val HOP = 256
        const val BANDS = 24
        private const val MIN_FRAMES = 64
        private val HANN = DoubleArray(NFFT) { 0.5 - 0.5 * cos(2 * PI * it / NFFT) }
        private val COS = DoubleArray(NFFT / 2) { cos(-2 * PI * it / NFFT) }
        private val SIN = DoubleArray(NFFT / 2) { sin(-2 * PI * it / NFFT) }

        /** In-place radix-2 FFT of [NFFT] points. */
        internal fun fft(re: DoubleArray, im: DoubleArray) {
            val n = NFFT
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= n) {
                val step = n / len
                var i = 0
                while (i < n) {
                    for (k in 0 until len / 2) {
                        val wr = COS[k * step]; val wi = SIN[k * step]
                        val u = i + k; val v = i + k + len / 2
                        val xr = re[v] * wr - im[v] * wi
                        val xi = re[v] * wi + im[v] * wr
                        re[v] = re[u] - xr; im[v] = im[u] - xi
                        re[u] += xr; im[u] += xi
                    }
                    i += len
                }
                len = len shl 1
            }
        }

    }
}
