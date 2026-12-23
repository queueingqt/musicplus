package com.musicplus.app.data

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder

/** Decoded audio, [channels] interleaved. */
class Pcm(val samples: ShortArray, val channels: Int)

/** Decodes a short MP3 file, or null when it cannot. A seam so tests need no Android. */
fun interface PcmDecoder {
    fun decode(file: File): Pcm?

    companion object {
        /** The phone's own decoder. */
        val device = PcmDecoder { file ->
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(file.absolutePath)
                val format = extractor.getTrackFormat(0)
                extractor.selectTrack(0)
                val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                codec = decoder
                decoder.configure(format, null, null, 0)
                decoder.start()
                var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val chunks = ArrayList<ShortArray>()
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var idle = 0
                while (idle < 100) {
                    if (!inputDone) {
                        val i = decoder.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val n = extractor.readSampleData(decoder.getInputBuffer(i)!!, 0)
                            if (n < 0) {
                                decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val o = decoder.dequeueOutputBuffer(info, 10_000)
                    if (o >= 0) {
                        idle = 0
                        val buffer = decoder.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val shorts = buffer.asShortBuffer()
                        chunks += ShortArray(shorts.remaining()).also { shorts.get(it) }
                        decoder.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    } else {
                        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) channels = decoder.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        idle++
                    }
                }
                val all = ShortArray(chunks.sumOf { it.size })
                var at = 0
                for (c in chunks) {
                    c.copyInto(all, at)
                    at += c.size
                }
                Pcm(all, channels)
            } catch (e: Exception) {
                AppLogger.d("Mp3Gapless", "could not decode ${file.name}: $e")
                null
            } finally {
                try { codec?.release() } catch (_: Exception) {}
                extractor.release()
            }
        }
    }
}

/**
 * Gapless playback for a transcoded MP3, from whatever server and whatever source format.
 *
 * An MP3 encoder puts a little silence before the song and after it, and a player can only leave it out if the file says how much: the
 * `Info` (or `Xing`) frame that LAME writes. A server transcoding on the fly cannot write it, so two songs that run into each other get
 * a gap. The silence before is a fixed amount. The silence after depends on the song's exact length, which the server does not send, so
 * it is measured: the last few frames are decoded and the near-silent run at their end is counted. [add] then writes the frame.
 */
class Mp3Gapless(private val decoder: PcmDecoder = PcmDecoder.device) {
    private class Frame(
        val header: ByteArray,
        val size: Int,
        val mpeg1: Boolean,
        val sampleRate: Int,
        val bitRateIndex: Int,
        val mono: Boolean,
    ) {
        val sideInfo get() = if (mpeg1) (if (mono) 17 else 32) else (if (mono) 9 else 17)
        fun sizeAt(index: Int) = (if (mpeg1) 144_000 else 72_000) * (if (mpeg1) MPEG1_KBPS else MPEG2_KBPS)[index] / sampleRate
    }

    /** A layer III frame header (MPEG-1, 2 or 2.5), or null. */
    private fun frame(h: ByteArray): Frame? {
        val b1 = h[1].toInt() and 0xff
        if (h[0].toInt() and 0xff != 0xff || b1 and 0xe0 != 0xe0 || (b1 ushr 1) and 3 != 1) return null
        val version = (b1 ushr 3) and 3 // 3: MPEG-1, 2: MPEG-2, 0: MPEG-2.5
        val bitRateIndex = (h[2].toInt() and 0xff) ushr 4
        val rateIndex = (h[2].toInt() ushr 2) and 3
        if (version == 1 || rateIndex == 3 || bitRateIndex == 0 || bitRateIndex == 15) return null
        val mpeg1 = version == 3
        val rate = MPEG1_RATES[rateIndex] / (if (mpeg1) 1 else if (version == 2) 2 else 4)
        val frame = Frame(h.copyOf(), 0, mpeg1, rate, bitRateIndex, mono = (h[3].toInt() and 0xc0) == 0xc0)
        val size = frame.sizeAt(bitRateIndex) + ((h[2].toInt() ushr 1) and 1)
        return Frame(frame.header, size, mpeg1, rate, bitRateIndex, frame.mono)
    }

    private class Audio(val first: Frame, val start: Int, val offsets: List<Long>, val end: Long, val constant: Boolean)

    /** Where the frames of [file] are; null when it is not an MP3 to put a frame into, or already says what it needs to. */
    private fun scan(file: RandomAccessFile): Audio? {
        val head = ByteArray(10)
        file.seek(0)
        if (file.read(head) < 10) return null
        var start = 0
        if (String(head, 0, 3, Charsets.US_ASCII) == "ID3") {
            start = 10 + (6..9).fold(0) { size, i -> (size shl 7) or (head[i].toInt() and 0x7f) }
            // iTunes keeps the same two amounts in the ID3 tag, and the player reads them from there.
            val tag = ByteArray(minOf(start, MAX_TAG_SEARCH))
            file.seek(0)
            file.readFully(tag, 0, minOf(tag.size.toLong(), file.length()).toInt())
            if ("iTunSMPB" in String(tag, Charsets.ISO_8859_1)) return null
        }
        val length = file.length()
        val offsets = ArrayList<Long>()
        var first: Frame? = null
        var constant = true
        var at = start.toLong()
        val h = ByteArray(4)
        while (at + 4 <= length) {
            file.seek(at)
            file.readFully(h)
            val next = frame(h) ?: break
            if (at + next.size > length) break
            val known = first
            if (known == null) {
                val body = ByteArray(minOf(next.size - 4, 64))
                file.readFully(body)
                val text = String(body, Charsets.ISO_8859_1)
                if ("Info" in text || "Xing" in text || "VBRI" in text) return null
                first = next
            } else {
                if (next.sampleRate != known.sampleRate || next.mpeg1 != known.mpeg1) return null
                if (next.bitRateIndex != known.bitRateIndex) constant = false
            }
            offsets += at
            at += next.size
        }
        // Anything after the last frame but a 128-byte ID3v1 tag means the walk stopped early, so the count is not the file's.
        if (first == null || offsets.size < MIN_FRAMES || length - at !in 0..128) return null
        return Audio(first, start, offsets, at, constant)
    }

    /** How many samples at the end of [audio] are silence the encoder added, measured by decoding its last frames. */
    private fun measurePadding(file: File, source: RandomAccessFile, audio: Audio): Int? {
        val from = audio.offsets[maxOf(0, audio.offsets.size - TAIL_FRAMES)]
        val tail = File("${file.path}.tail.part")
        try {
            val bytes = ByteArray((audio.end - from).toInt())
            source.seek(from)
            source.readFully(bytes)
            tail.writeBytes(bytes)
            val pcm = decoder.decode(tail) ?: return null
            val count = pcm.samples.size / pcm.channels
            if (count <= REFERENCE_FROM) return null
            fun loudness(i: Int) = (0 until pcm.channels).maxOf { kotlin.math.abs(pcm.samples[i * pcm.channels + it].toInt()) }
            // "Silent" is judged against how loud the song is just before it can end.
            val reference = (count - REFERENCE_FROM until count - MAX_PADDING).maxOf { loudness(it) }
            val limit = maxOf(2.0, reference * SILENCE_SHARE)
            var quiet = 0
            while (quiet < MAX_PADDING && loudness(count - 1 - quiet) <= limit) quiet++
            return quiet.coerceAtLeast(MIN_PADDING)
        } finally {
            tail.delete()
        }
    }

    /**
     * Writes the frame into [file]. Returns false, leaving the file as it was, when there is nothing to do or it cannot be done; it
     * never throws, since a song with a small gap is still a song.
     */
    fun add(file: File): Boolean = try {
        RandomAccessFile(file, "r").use { source ->
            val audio = scan(source)
            val padding = audio?.let { measurePadding(file, source, it) }
            if (audio != null && padding != null) rewrite(file, audio, padding) else false
        }
    } catch (e: Exception) {
        AppLogger.d("Mp3Gapless", "${file.name}: $e")
        false
    }

    private fun rewrite(file: File, audio: Audio, padding: Int): Boolean {
        val rewritten = File("${file.path}.gapless.part")
        try {
            file.inputStream().use { input ->
                rewritten.outputStream().use { output ->
                    val tag = ByteArray(audio.start)
                    var read = 0
                    while (read < tag.size) read += input.read(tag, read, tag.size - read).also { if (it < 0) return false }
                    output.write(tag)
                    output.write(infoFrame(audio, padding))
                    input.copyTo(output)
                }
            }
            AppLogger.d("Mp3Gapless", "${file.name}: ${audio.offsets.size} frames, $padding samples of padding")
            return rewritten.renameTo(file)
        } finally {
            rewritten.delete()
        }
    }

    private fun infoFrame(audio: Audio, padding: Int): ByteArray {
        val like = audio.first
        // Same kind of frame as the audio, at the first bitrate big enough to hold the tag.
        var index = like.bitRateIndex
        while (like.sizeAt(index) < 4 + like.sideInfo + TAG_BYTES) index++
        // No CRC, no padding byte.
        val header = like.header.copyOf()
        header[1] = (header[1].toInt() or 1).toByte()
        header[2] = ((header[2].toInt() and 0x0d) or (index shl 4)).toByte()
        val out = ByteArray(like.sizeAt(index))
        header.copyInto(out)
        var at = 4 + like.sideInfo
        fun put(bytes: ByteArray) {
            bytes.copyInto(out, at)
            at += bytes.size
        }
        fun int(value: Long) = put(ByteArray(4) { (value ushr (24 - 8 * it)).toByte() })
        put((if (audio.constant) "Info" else "Xing").toByteArray(Charsets.US_ASCII))
        int(0x0F) // frame count, byte count, seek table and quality follow
        val frames = audio.offsets.size
        val total = audio.end - audio.start + out.size
        int(frames.toLong())
        int(total)
        // Seek table: where each hundredth of the playing time is, in 256ths of the bytes.
        put(ByteArray(100) { ((audio.offsets[(it.toLong() * frames / 100).toInt()] - audio.start + out.size) * 256 / total).toByte() })
        int(0)
        val lame = at
        put("LAME3.100".toByteArray(Charsets.US_ASCII))
        val gap = (ENCODER_DELAY shl 12) or padding
        for (i in 0..2) out[lame + 21 + i] = (gap ushr (16 - 8 * i)).toByte()
        return out
    }

    private companion object {
        /** The silence LAME puts before the first sample. */
        const val ENCODER_DELAY = 576

        /** What LAME's silence after the last sample comes to, at the least and at the most. */
        const val MIN_PADDING = 576
        const val MAX_PADDING = 1727

        /** A sample this far below the level before it counts as silence. */
        const val SILENCE_SHARE = 0.12

        /** Where, counted back from the end, the level is read. */
        const val REFERENCE_FROM = 4600
        const val TAIL_FRAMES = 16
        const val MIN_FRAMES = 10
        const val MAX_TAG_SEARCH = 1 shl 20
        const val TAG_BYTES = 4 + 4 + 4 + 4 + 100 + 4 + 36

        val MPEG1_KBPS = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
        val MPEG2_KBPS = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
        val MPEG1_RATES = intArrayOf(44100, 48000, 32000)
    }
}
