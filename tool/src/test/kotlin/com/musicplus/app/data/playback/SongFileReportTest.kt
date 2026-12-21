package com.musicplus.app.data.playback

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SongFileReportTest {
    private fun dir(name: String) = File(kotlin.io.path.createTempDirectory("report").toFile(), name).also { it.mkdirs() }

    @Test
    fun listsACopyAndAHalfWrittenPartWithSizeAndAge() {
        val cache = dir("streamcache")
        File(cache, "srv_song1-192.mp3").writeBytes(ByteArray(100)).also { File(cache, "srv_song1-192.mp3").setLastModified(1_000_000) }
        File(cache, "srv_song1-192.mp3.part").writeBytes(ByteArray(7))
        File(cache, "srv_song10-192.mp3").writeBytes(ByteArray(5))
        val text = SongFileReport.of("srv:song1", listOf(cache), nowMs = File(cache, "srv_song1-192.mp3").lastModified() + 12_000)
        assertTrue("-192.mp3 100 B, modified 12s ago, readable" in text, text)
        assertTrue("-192.mp3.part 7 B" in text, text)
        assertTrue("song10" !in text, "another song's file must not match: $text")
    }

    @Test
    fun saysWhenThereIsNothing() {
        assertEquals("downloads: none | streamcache: none", SongFileReport.of("srv:x", listOf(dir("downloads"), dir("streamcache"))))
    }
}

/** The words Now Playing uses for a failure: plain, and only blaming the server or the VPN where they can be at fault. */
class FailureWordsTest {
    @Test
    fun aCutOffDownloadIsTheConnectionDroppingNotJustNetworkError() {
        assertEquals("connection dropped", loadFailureReason(java.io.IOException()))
        assertEquals("server too slow", loadFailureReason(java.net.SocketTimeoutException()))
        assertEquals("server not found", loadFailureReason(java.nio.channels.UnresolvedAddressException()))
        assertEquals("can't connect", loadFailureReason(java.net.ConnectException("refused")))
    }

    @Test
    fun aFileOnThePhoneNeverBlamesTheServerOrTheVpn() {
        val onPhone = playerErrorText("Source", "ERROR_CODE_IO_UNSPECIFIED", fromServer = false)
        assertEquals("can't read song file", onPhone)
        assertEquals("can't reach server", playerErrorText("Source", "ERROR_CODE_IO_UNSPECIFIED", fromServer = true))
        assertEquals("connection lost, will resume", playerErrorText("Source", "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", fromServer = true))
        assertEquals("song file is missing", playerErrorText("Source", "ERROR_CODE_IO_FILE_NOT_FOUND", fromServer = false))
    }
}
