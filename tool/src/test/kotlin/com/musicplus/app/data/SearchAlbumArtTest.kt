package com.musicplus.app.data

import com.musicplus.app.Album
import com.musicplus.app.Track
import kotlin.test.Test
import kotlin.test.assertEquals

/** A list of songs from one album must ask for one picture, not one per song (search, reported live 2026-12-08). */
class SearchAlbumArtTest {
    private fun song(id: String, albumId: String?, art: String?) = Track(
        id = id, title = id, albumId = albumId, albumName = null, artistId = null, artistName = null, trackNumber = null,
        durationSec = 100, coverArtId = art, isFavorite = false, downloadStatus = null, localFilePath = null,
    )

    private fun album(id: String, art: String?) = Album(id, id, null, null, art, 1, 1, null, false)

    private fun results(vararg tracks: Track) = SearchResults(emptyList(), emptyList(), tracks.toList())

    @Test
    fun songsOfAKnownAlbumShareTheAlbumsPicture() {
        val out = shareAlbumArt(results(song("s:1", "s:al", "mf-1"), song("s:2", "s:al", "mf-2")), mapOf("s:al" to "al-1"))
        assertEquals(listOf("al-1", "al-1"), out.tracks.map { it.coverArtId })
    }

    @Test
    fun withTheAlbumUnknownTheFirstSongStandsForTheRest() {
        val out = shareAlbumArt(results(song("s:1", "s:al", "mf-1"), song("s:2", "s:al", "mf-2"), song("s:3", "s:other", "mf-3")), emptyMap())
        assertEquals(listOf("mf-1", "mf-1", "mf-3"), out.tracks.map { it.coverArtId })
    }

    @Test
    fun aSongWithoutAnAlbumKeepsItsOwnPictureAndOneWithoutAnyStaysWithout() {
        val out = shareAlbumArt(results(song("s:1", null, "mf-1"), song("s:2", "s:al", null)), emptyMap())
        assertEquals(listOf("mf-1", null), out.tracks.map { it.coverArtId })
    }

    @Test
    fun anAlbumWithAPictureFillsInASongThatHasNone() {
        val out = shareAlbumArt(results(song("s:1", "s:al", null)), mapOf("s:al" to "al-1"))
        assertEquals(listOf("al-1"), out.tracks.map { it.coverArtId })
    }
}
