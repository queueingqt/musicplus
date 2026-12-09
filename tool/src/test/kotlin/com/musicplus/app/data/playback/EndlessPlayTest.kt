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
        history: Map<String, PlayStat> = emptyMap(),
        now: Long = DAY * 100,
    ) = Suggestions.pick(candidates, queue, queue.mapTo(HashSet()) { it.id } + recent, count, playable, history, now, Random(1)).map { it.id }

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

    // ---- the play history: popularity against repetition ----

    private val now = DAY * 100

    private fun heard(count: Int, agoMs: Long) = PlayStat(count, now - agoMs)

    @Test
    fun aSongNeverHeardIsNeitherHelpedNorHindered() {
        assertEquals(0.0, Suggestions.historyAdjustment(null, now))
        assertEquals(0.0, Suggestions.historyAdjustment(PlayStat(0, now), now))
    }

    @Test
    fun popularityGrowsWithTheCountButFlattensOut() {
        val long = 30 * DAY // so long ago that the repeat penalty is nil
        val few = Suggestions.historyAdjustment(heard(2, long), now)
        val some = Suggestions.historyAdjustment(heard(10, long), now)
        val loved = Suggestions.historyAdjustment(heard(Suggestions.POPULARITY_SATURATION, long), now)
        val absurd = Suggestions.historyAdjustment(heard(10_000, long), now)
        assertTrue(few > 0 && few < some && some < loved, "$few $some $loved")
        assertEquals(loved, absurd, 1e-6, "ten thousand plays are worth no more than twenty")
        assertEquals(Suggestions.POPULARITY_BONUS, loved, 0.01)
    }

    @Test
    fun theRepeatPenaltyStartsLargeAndHalvesEveryHalfLife() {
        val justNow = Suggestions.historyAdjustment(heard(1, 0), now) - Suggestions.historyAdjustment(heard(1, 400 * DAY), now)
        val halfLife = (Suggestions.REPEAT_HALF_LIFE_HOURS * 3_600_000).toLong()
        val afterOne = Suggestions.historyAdjustment(heard(1, halfLife), now) - Suggestions.historyAdjustment(heard(1, 400 * DAY), now)
        assertEquals(-Suggestions.REPEAT_PENALTY, justNow, 0.01)
        assertEquals(justNow / 2, afterOne, 0.01)
    }

    @Test
    fun aWellLovedSongHeardMinutesAgoIsHeldBackButComesBackWithinAboutADay() {
        val minutesAgo = Suggestions.historyAdjustment(heard(50, 10 * 60_000L), now)
        val yesterday = Suggestions.historyAdjustment(heard(50, DAY), now)
        val lastWeek = Suggestions.historyAdjustment(heard(50, 7 * DAY), now)
        assertTrue(minutesAgo < -1.5, "held back right after: $minutesAgo")
        assertTrue(yesterday > 0, "popular again after a day: $yesterday")
        assertTrue(lastWeek > yesterday, "and more so later: $lastWeek")
    }

    @Test
    fun aPopularSongNotHeardLatelyBeatsOneNeverHeard() {
        val got = pick(listOf(cand(track("new", artist = "A")), cand(track("loved", artist = "B"))), count = 1, history = mapOf("loved" to heard(30, 3 * DAY)))
        assertEquals(listOf("loved"), got)
    }

    @Test
    fun aSongJustHeardLosesToOneNeverHeardEvenIfItIsPopular() {
        val got = pick(listOf(cand(track("loved", artist = "A")), cand(track("new", artist = "B"))), count = 1, history = mapOf("loved" to heard(500, 5 * 60_000L)))
        assertEquals(listOf("new"), got)
    }

    @Test
    fun theHistoryNeverEmptiesTheListASmallLibraryStillGetsMusic() {
        val candidates = listOf("a", "b", "c").map { cand(track(it, artist = it)) }
        val all = candidates.associate { it.track.id to heard(3, 60_000L) }
        assertEquals(3, pick(candidates, history = all).size, "everything was heard a minute ago: the repeats come last, but they come")
    }

    @Test
    fun theHistoryOfASongCountsAcrossTiers() {
        val got = pick(
            listOf(cand(track("fresh", artist = "A"), SuggestionTier.SIMILAR_ARTISTS), cand(track("tired", artist = "B"), SuggestionTier.SIMILAR_SONGS)),
            count = 1, history = mapOf("tired" to heard(1, 60_000L)),
        )
        assertEquals(listOf("fresh"), got, "a song heard a minute ago falls below even a worse tier")
    }

    // ---- what counts as already there ----

    @Test
    fun alreadyThereIsTheUpcomingSongsAndTheRecentlyPlayedWindow() {
        val s = state(100, 60)
        val there = EndlessPlay.alreadyThere(s)
        assertTrue("q99" in there && "q60" in there, "the upcoming and the current")
        assertTrue("q35" in there && "q34" !in there, "the last ${EndlessPlay.RECENTLY_PLAYED_WINDOW} before the current")
    }

    @Test
    fun aShortQueueIsAllAlreadyThere() {
        assertEquals(setOf("q0", "q1", "q2"), EndlessPlay.alreadyThere(state(3, 1)))
    }

    private companion object {
        const val DAY = 24 * 3_600_000L
    }

    private fun standing(on: Set<String>, down: Set<String> = emptySet(), vararg all: String) = com.musicplus.app.data.ServerStanding(
        servers = all.map { com.musicplus.app.data.ServerProfile(id = it, name = it, baseUrl = "http://$it", username = "u", password = "p") },
        enabled = on,
        unreachable = down,
    )

    @Test
    fun suggestionsComeFromTheLastSongsServerWhileItAnswers() {
        val st = standing(setOf("a", "b"), emptySet(), "a", "b")
        assertEquals("b", EndlessPlay.sourceServer(listOf("a", "b"), st))
    }

    @Test
    fun aQueueStrandedOnADeadServerIsOfferedASongOfAServerThatAnswers() {
        // The last song's server is off, an earlier song's is fine: that one.
        assertEquals("a", EndlessPlay.sourceServer(listOf("a", "b"), standing(setOf("a"), emptySet(), "a", "b")))
        // Every song's server is off or unreachable, a third server is up: that one.
        assertEquals("c", EndlessPlay.sourceServer(listOf("a", "b"), standing(setOf("b", "c"), setOf("b"), "a", "b", "c")))
        // Nothing answers: nothing to offer.
        assertEquals(null, EndlessPlay.sourceServer(listOf("a"), standing(emptySet(), emptySet(), "a", "b")))
        assertEquals(null, EndlessPlay.sourceServer(emptyList(), standing(setOf("a"), emptySet(), "a")))
    }
}
