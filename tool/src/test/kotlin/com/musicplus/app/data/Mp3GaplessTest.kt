package com.musicplus.app.data

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Mp3GaplessTest {
    private val file = File.createTempFile("gapless", ".mp3")

    /** A decoder whose last frames are loud and then silent for [quiet] samples. */
    private fun decoding(quiet: Int) = Mp3Gapless {
        Pcm(ShortArray(2 * 8000) { if (it < 2 * (8000 - quiet)) 10_000 else 0 }, channels = 2)
    }

    @AfterTest
    fun cleanUp() {
        file.delete()
    }

    /** Silent frames with the given header and size, as a server's transcode has them: no Info frame. */
    private fun frames(count: Int, b1: Int = 0xFB, b2: Int = 0xE0, b3: Int = 0x44, size: Int = 1044): ByteArray {
        val frame = ByteArray(size)
        byteArrayOf(0xFF.toByte(), b1.toByte(), b2.toByte(), b3.toByte()).copyInto(frame)
        return ByteArray(count * size) { frame[it % size] }
    }

    private fun tagAt(bytes: ByteArray, sideInfo: Int = 32) = String(bytes, 4 + sideInfo, 4, Charsets.US_ASCII)

    private fun delayAndPadding(bytes: ByteArray, sideInfo: Int = 32): Pair<Int, Int> {
        // "Info" 4, flags 4, frames 4, bytes 4, seek table 100, quality 4, then 21 bytes into the LAME part
        val at = 4 + sideInfo + 4 + 4 + 4 + 4 + 100 + 4 + 21
        val v = (0..2).fold(0) { n, i -> (n shl 8) or (bytes[at + i].toInt() and 0xff) }
        return (v ushr 12) to (v and 0xfff)
    }

    private fun assertKeptAfterTheNewFrame(audio: ByteArray) {
        val written = file.readBytes()
        assertContentEquals(audio, written.copyOfRange(written.size - audio.size, written.size))
    }

    @Test
    fun writesTheMeasuredSilenceIntoAnInfoFrame() {
        val audio = frames(20)
        file.writeBytes(audio)
        assertTrue(decoding(quiet = 900).add(file))
        assertEquals("Info", tagAt(file.readBytes()))
        assertEquals(576 to 900, delayAndPadding(file.readBytes()))
        assertKeptAfterTheNewFrame(audio)
    }

    @Test
    fun theSilenceIsKeptWithinWhatAnEncoderAdds() {
        file.writeBytes(frames(20))
        decoding(quiet = 100).add(file)
        assertEquals(576, delayAndPadding(file.readBytes()).second)
        file.writeBytes(frames(20))
        decoding(quiet = 5_000).add(file)
        assertEquals(1727, delayAndPadding(file.readBytes()).second)
    }

    @Test
    fun aVariableBitrateFileGetsAXingFrame() {
        val audio = frames(10) + frames(10, b2 = 0x90, size = 417)
        file.writeBytes(audio)
        assertTrue(decoding(quiet = 900).add(file))
        assertEquals("Xing", tagAt(file.readBytes()))
        assertKeptAfterTheNewFrame(audio)
    }

    @Test
    fun aLowSampleRateMonoFileIsDoneToo() {
        // MPEG-2, 22.05 kHz, mono, 32 kbps: frames too small for the tag, so its frame is a bigger one.
        val audio = frames(20, b1 = 0xF3, b2 = 0x40, b3 = 0xC4, size = 104)
        file.writeBytes(audio)
        assertTrue(decoding(quiet = 900).add(file))
        assertEquals("Info", tagAt(file.readBytes(), sideInfo = 9))
        assertEquals(576 to 900, delayAndPadding(file.readBytes(), sideInfo = 9))
        assertKeptAfterTheNewFrame(audio)
    }

    @Test
    fun aFileThatAlreadySaysIsLeftAlone() {
        file.writeBytes(frames(20))
        decoding(quiet = 900).add(file)
        val once = file.readBytes()
        assertFalse(decoding(quiet = 1000).add(file))
        assertContentEquals(once, file.readBytes())
    }

    @Test
    fun whatIsNotAnMp3IsLeftAlone() {
        val ogg = "OggS".toByteArray() + ByteArray(5_000)
        file.writeBytes(ogg)
        assertFalse(decoding(quiet = 900).add(file))
        assertContentEquals(ogg, file.readBytes())
    }

    @Test
    fun aFileThatCannotBeDecodedIsLeftAlone() {
        val audio = frames(20)
        file.writeBytes(audio)
        assertFalse(Mp3Gapless { null }.add(file))
        assertContentEquals(audio, file.readBytes())
    }
}
