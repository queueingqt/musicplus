package com.musicplus.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Issue #56: the album lookup must not run again for a playback tick that did not change the song. */
class AlbumArtIdFlowTest {
    private fun track(id: String, album: String) = Track(
        id = id, title = id, albumId = album, albumName = null, artistId = null, artistName = null, trackNumber = null,
        durationSec = 100, coverArtId = "own-$id", isFavorite = false, downloadStatus = null, localFilePath = null,
    )

    private fun album(id: String) = Album(id, id, null, null, "cover-$id", 1, 100, null, false)

    /** A list that counts how many of its items were looked at. */
    private class Counting(private val items: List<Album>) : AbstractList<Album>() {
        var looked = 0
        override val size get() = items.size
        override fun get(index: Int): Album { looked++; return items[index] }
    }

    @Test
    fun ticksOfTheSameSongDoNotScanTheAlbumsAgain() = runBlocking {
        val albums = Counting(List(2_000) { album("a$it") } + album("mine"))
        val song = track("s1", "mine")
        val state = MutableStateFlow(PlaybackState(queue = listOf(song), currentIndex = 0))
        val flow = albumArtIdFlow(state, flowOf(albums), flowOf(null))
        val seen = mutableListOf<String?>()
        val job = launch(Dispatchers.Unconfined) { flow.collect { seen += it } }
        repeat(100) { state.value = state.value.copy(positionMs = it * 250L) }
        job.cancel()
        assertEquals(listOf<String?>("cover-mine"), seen.distinct())
        assertTrue(albums.looked <= 2_001, "one scan for 100 ticks, not 100: looked at ${albums.looked}")
    }

    @Test
    fun aDifferentSongIsLookedUp() = runBlocking {
        val albums = listOf(album("x"), album("y"))
        val state = MutableStateFlow(PlaybackState(queue = listOf(track("s1", "x"), track("s2", "y")), currentIndex = 0))
        val flow = albumArtIdFlow(state, flowOf(albums), flowOf(null))
        assertEquals("cover-x", flow.first())
        state.value = state.value.copy(currentIndex = 1)
        assertEquals("cover-y", flow.first())
    }
}
