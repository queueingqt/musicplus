package com.musicplus.app.data.playback

import com.musicplus.app.PlaybackState
import com.musicplus.app.Track
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EndlessPlayTest {
    /** Whether a start would be allowed at [nowMs], without leaving a request running. */
    private fun EndlessPlayGate.probe(nowMs: Long): Boolean {
        val ok = tryStart(nowMs)
        if (ok) cancel()
        return ok
    }

    private fun track(id: String, artist: String? = null, favorite: Boolean = false) = Track(
        id = id, title = id, albumId = null, albumName = null, artistId = null, artistName = artist, trackNumber = null,
        durationSec = 100, coverArtId = null, isFavorite = favorite, downloadStatus = null, localFilePath = null,
    )

    private fun state(size: Int, index: Int, endless: Boolean = true, playing: Boolean = true) =
        PlaybackState(queue = (0 until size).map { track("q$it") }, currentIndex = index, endlessPlay = endless, isPlaying = playing)

    private val all: (Track) -> Boolean = { true }

    // ---- when to add ----

    @Test
    fun nothingIsAddedWhileEndlessPlayIsOff() {
        assertEquals(0, EndlessPlay.wanted(state(3, 2, endless = false), all))
    }

    @Test
    fun nothingIsAddedWhileNothingIsPlaying() {
        assertEquals(0, EndlessPlay.wanted(state(3, 2, playing = false), all), "a restored or paused queue is left alone")
    }

    @Test
    fun nothingIsAddedToAnEmptyQueueOrWithNoCurrentSong() {
        assertEquals(0, EndlessPlay.wanted(PlaybackState(endlessPlay = true), all))
        assertEquals(0, EndlessPlay.wanted(state(3, -1), all))
        assertEquals(0, EndlessPlay.wanted(state(3, 9), all))
    }

    @Test
    fun aTopUpStartsWhenFewerThanThreeSongsRemain() {
        assertEquals(EndlessPlay.BATCH, EndlessPlay.wanted(state(10, 9), all), "none ahead")
        assertEquals(EndlessPlay.BATCH, EndlessPlay.wanted(state(10, 7), all), "two ahead")
        assertEquals(0, EndlessPlay.wanted(state(10, 6), all), "three ahead is enough")
    }

    @Test
    fun songsThatCannotBePlayedDoNotCountAsAhead() {
        // Three songs remain, but one of them cannot play: only two do.
        assertEquals(EndlessPlay.BATCH, EndlessPlay.wanted(state(10, 6)) { it.id != "q8" })
    }

    // ---- not asking again too soon ----

    @Test
    fun onlyOneRequestRunsAtATime() {
        val gate = EndlessPlayGate()
        assertTrue(gate.tryStart(0))
        assertFalse(gate.tryStart(1), "one is still running")
        gate.finished(added = 5, nowMs = 2)
        assertFalse(gate.tryStart(3), "a short spacing after a success")
        assertTrue(gate.tryStart(2 + EndlessPlayGate.MIN_SPACING_MS))
    }

    @Test
    fun eachMissWaitsTwiceAsLongUpToTheCap() {
        val gate = EndlessPlayGate()
        var now = 0L
        val waits = (1..7).map {
            assertTrue(gate.tryStart(now))
            gate.finished(added = 0, nowMs = now)
            val wait = generateSequence(0L) { it + 1_000L }.first { w -> gate.probe(now + w) }
            now += wait
            wait
        }
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L, 300_000L), waits)
    }

    @Test
    fun resetForgetsAMissAtOnce() {
        val gate = EndlessPlayGate()
        assertTrue(gate.tryStart(0))
        gate.finished(0, 0)
        gate.reset()
        assertTrue(gate.tryStart(1))
    }

    @Test
    fun aSuccessClearsTheBackoff() {
        val gate = EndlessPlayGate()
        assertTrue(gate.tryStart(0))
        gate.finished(0, 0)
        assertFalse(gate.tryStart(1_000))
        assertTrue(gate.tryStart(EndlessPlayGate.FIRST_BACKOFF_MS))
        gate.finished(3, EndlessPlayGate.FIRST_BACKOFF_MS)
        assertFalse(gate.tryStart(EndlessPlayGate.FIRST_BACKOFF_MS + 1), "only a short spacing after a success")
        assertTrue(gate.tryStart(EndlessPlayGate.FIRST_BACKOFF_MS + EndlessPlayGate.MIN_SPACING_MS))
    }

    // ---- which songs ----

    private fun cand(t: Track, tier: SuggestionTier = SuggestionTier.LOCAL, taste: Boolean = false) = Candidate(t, tier, taste)

    private fun pick(
        candidates: List<Candidate>,
        queue: List<Track> = emptyList(),
        recent: Set<String> = emptySet(),
        count: Int = 5,
        playable: (Track) -> Boolean = all,
    ) = Suggestions.pick(candidates, queue, recent, count, playable, Random(1)).map { it.id }

    @Test
    fun neverASongAlreadyQueuedOrHeardLately() {
        val queue = listOf(track("a"), track("b"))
        val got = pick(listOf("a", "b", "c", "d").map { cand(track(it)) }, queue, recent = setOf("c"))
        assertEquals(listOf("d"), got)
    }

    @Test
    fun neverASongThatCannotBePlayed() {
        val got = pick(listOf("a", "b").map { cand(track(it)) }, playable = { it.id != "a" })
        assertEquals(listOf("b"), got)
    }

    @Test
    fun aSongFoundTwiceCountsOnceUnderItsBestTier() {
        val got = Suggestions.pick(
            listOf(cand(track("a"), SuggestionTier.LOCAL), cand(track("a"), SuggestionTier.SIMILAR_SONGS), cand(track("b"), SuggestionTier.SIMILAR_ARTISTS)),
            emptyList(), emptySet(), 5, all, random = Random(1),
        )
        assertEquals(setOf("a", "b"), got.map { it.id }.toSet())
        assertEquals(2, got.size)
    }

    @Test
    fun theServersOwnSimilarSongsComeBeforeTheLocalLibrary() {
        val candidates = (0 until 20).map { cand(track("local$it", artist = "x$it")) } + cand(track("similar", artist = "y"), SuggestionTier.SIMILAR_SONGS)
        assertEquals("similar", pick(candidates, count = 1).single(), "the best tier outweighs the whole jitter")
    }

    @Test
    fun aFavoriteAndTheTasteOfWhatPlayedLatelyRankHigher() {
        // Same tier, so only the bonuses and (at most 0.75 of) jitter differ: favorite 0.5 + taste 0.4 clear it.
        val queue = listOf(track("q", artist = "Liked"))
        val candidates = listOf(
            cand(track("plain", artist = "A")), cand(track("plain2", artist = "B")),
            cand(track("loved", artist = "Liked", favorite = true)),
        )
        assertEquals("loved", pick(candidates, queue, count = 1).single())
        val byGenre = listOf(cand(track("plain", artist = "A")), cand(track("g", artist = "B"), taste = true), cand(track("g2", artist = "C"), taste = true))
        assertEquals(setOf("g", "g2"), pick(byGenre, count = 2).toSet())
    }

    @Test
    fun noMoreThanTwoByOneArtistInARow() {
        val candidates = (1..6).map { cand(track("same$it", artist = "Same"), SuggestionTier.SIMILAR_SONGS) } +
            (1..2).map { cand(track("other$it", artist = "Other")) }
        val got = Suggestions.pick(candidates, emptyList(), emptySet(), 5, all, random = Random(1))
        val artists = got.map { it.artistName }
        assertTrue(artists.windowed(3).none { w -> w.distinct().size == 1 }, "$artists")
        assertEquals(5, got.size, "Same, Same, then Other, Other break the run, then Same again")
    }

    @Test
    fun theRunCountsTheEndOfTheQueueTheNewSongsFollow() {
        val queue = listOf(track("q1", artist = "Same"), track("q2", artist = "Same"))
        val got = Suggestions.pick(listOf(cand(track("s", artist = "Same")), cand(track("o", artist = "Other"))), queue, emptySet(), 5, all, random = Random(1))
        assertEquals(listOf("o", "s"), got.map { it.id }, "Same cannot follow two of itself, so Other goes between")
    }

    @Test
    fun songsThatNameNoArtistAreNeverARun() {
        val got = pick((1..5).map { cand(track("n$it")) })
        assertEquals(5, got.size)
    }

    @Test
    fun askingForNothingOrHavingNothingGivesNothing() {
        assertEquals(emptyList(), pick(listOf(cand(track("a"))), count = 0))
        assertEquals(emptyList(), pick(emptyList()))
    }
}
