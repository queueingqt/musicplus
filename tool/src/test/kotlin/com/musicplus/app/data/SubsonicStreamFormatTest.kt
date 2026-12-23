package com.musicplus.app.data

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A transcode is asked for as MP3, which the phone can decode in hardware; the server's own default (Opus) it cannot. */
class SubsonicStreamFormatTest {
    private val api = SubsonicApi("sub", SubsonicClient(ServerConfig("http://127.0.0.1:1", "u", "p"), {}), null)

    @Test
    fun aCappedStreamAsksForMp3() {
        val url = api.streamUrl("sub:1", 320)
        assertTrue("maxBitRate=320" in url)
        assertTrue("format=mp3" in url)
    }

    @Test
    fun theOriginalIsLeftAsItIs() {
        assertFalse("format=" in api.streamUrl("sub:1", null))
    }
}
