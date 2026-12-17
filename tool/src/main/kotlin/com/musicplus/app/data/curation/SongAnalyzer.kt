package com.musicplus.app.data.curation

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/** What analysing one file came to. */
sealed interface AnalyzeResult {
    data class Done(val analysis: SongAnalysis, val method: String) : AnalyzeResult
    data class Failed(val reason: String) : AnalyzeResult
}

/**
 * Measures a song from its file with the phone's own decoders (MediaExtractor + MediaCodec): integrated loudness and the energy
 * features. Blocking and CPU-heavy, so the caller runs it off the main thread and one song at a time.
 *
 * How much of the song: lossless files (FLAC, WAV) are decoded whole, because that is cheap (about 4 s for a 4 minute FLAC on the Light
 * Phone III) and exact; a file under [WHOLE_UNDER_SEC] likewise. Anything else is measured from [WINDOWS] windows of [WINDOW_SEC] s
 * spread evenly over the song: on 55 real songs that put the loudness within 0.89 LU of the whole-song value at worst (0 of 55 off by
 * more than 1 LU) for a third of the cost of decoding it all. A single middle window was off by 17 LU in the worst case
 * (REPORT.md 3.3), which is why it is not used.
 */
class SongAnalyzer {
    fun analyze(path: String): AnalyzeResult {
        if (!File(path).isFile) return AnalyzeResult.Failed("no file")
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(path)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; format = f; break }
            }
            if (track < 0 || format == null) return AnalyzeResult.Failed("no audio track")
            extractor.selectTrack(track)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val lossless = mime == MediaFormat.MIMETYPE_AUDIO_FLAC || mime == MediaFormat.MIMETYPE_AUDIO_RAW
            val whole = lossless || durationUs <= 0L || durationUs <= WHOLE_UNDER_SEC * 1_000_000L
            val windows = if (whole) 1 else WINDOWS

            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var meter = LoudnessMeter(sampleRate, channels)
            var features = FeatureAccumulator(sampleRate)
            var formatKnown = false

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()

            for (k in 0 until windows) {
                var startUs = 0L
                val windowUs = (WINDOW_SEC * 1_000_000L)
                if (!whole) {
                    val centre = ((k + 0.5) / windows * durationUs).toLong()
                    startUs = max(0L, min(durationUs - windowUs, centre - windowUs / 2))
                    extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    if (k > 0) codec.flush()
                }
                var maxFrames = if (whole) Long.MAX_VALUE else (WINDOW_SEC * sampleRate).toLong()
                var got = 0L
                var inDone = false
                var outDone = false
                var spins = 0
                while (!outDone && got < maxFrames) {
                    if (!inDone) {
                        val ii = codec.dequeueInputBuffer(10_000)
                        if (ii >= 0) {
                            val ib = codec.getInputBuffer(ii)!!
                            val n = extractor.readSampleData(ib, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inDone = true
                            } else {
                                codec.queueInputBuffer(ii, 0, n, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val oi = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val of = codec.outputFormat
                            val sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            val ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            encoding = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) of.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                            if (!formatKnown || sr != sampleRate || ch != channels) {
                                sampleRate = sr; channels = ch
                                meter = LoudnessMeter(sr, ch); features = FeatureAccumulator(sr)
                            }
                            formatKnown = true
                            if (!whole) maxFrames = (WINDOW_SEC * sampleRate).toLong()
                        }
                        oi >= 0 -> {
                            if (info.size > 0 && info.presentationTimeUs >= startUs && got < maxFrames) {
                                val ob = codec.getOutputBuffer(oi)!!
                                ob.position(info.offset); ob.limit(info.offset + info.size); ob.order(ByteOrder.LITTLE_ENDIAN)
                                val bytes = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                                val frames = info.size / (bytes * channels)
                                val take = min(frames.toLong(), maxFrames - got).toInt()
                                val buf = FloatArray(take * channels)
                                for (q in buf.indices) buf[q] = if (bytes == 4) ob.getFloat() else ob.getShort() / 32768f
                                meter.push(buf, channels, take)
                                features.push(buf, channels, take)
                                got += take
                            }
                            codec.releaseOutputBuffer(oi, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                            spins = 0
                        }
                        else -> if (++spins > MAX_IDLE_SPINS) return AnalyzeResult.Failed("decoder stalled")
                    }
                }
                features.endWindow()
            }

            val lufs = meter.lufs() ?: return AnalyzeResult.Failed("silent or too short")
            val (onset, centroid, crest) = features.result() ?: return AnalyzeResult.Failed("too little audio")
            return AnalyzeResult.Done(SongAnalysis(lufs, onset, centroid, crest), if (whole) "whole" else "${WINDOWS}x${WINDOW_SEC}s")
        } catch (e: Exception) {
            return AnalyzeResult.Failed(e.message ?: "decoder error")
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    companion object {
        const val WINDOWS = 12
        const val WINDOW_SEC = 5
        const val WHOLE_UNDER_SEC = 90L
        private const val MAX_IDLE_SPINS = 500
    }
}
