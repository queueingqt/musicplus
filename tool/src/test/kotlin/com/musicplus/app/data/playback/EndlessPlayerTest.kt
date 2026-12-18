package com.musicplus.app.data.playback

import com.musicplus.app.PlaybackState
import com.musicplus.app.Track
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Endless play wired to a fake state, a fake source and a fake queue: when it asks, what it adds, and when it stays quiet. */
class EndlessPlayerTest {
    private fun track(id: String, artist: String? = null) = Track(
        id = id, title = id, albumId = null, albumName = null, artistId = null, artistName = artist, trackNumber = null,
        durationSec = 100, coverArtId = null, isFavorite = false, downloadStatus = null, localFilePath = null,
    )

    private class Rig(val scope: CoroutineScope, queueSize: Int, index: Int, endless: Boolean = true, playing: Boolean = true) {
        val state = MutableStateFlow(
            PlaybackState(queue = (0 until queueSize).map { Track("s:q$it", "q$it", null, null, null, null, null, 100, null, false, null, null) }, currentIndex = index, endlessPlay = endless, isPlaying = playing),
        )
        var now = 0L
        var asked = 0
        val added = mutableListOf<List<Track>>()
        var candidates: suspend (List<Track>) -> List<Candidate> = { emptyList() }
        var stats: Map<String, PlayStat> = emptyMap()
        var wall = 1_000_000_000L
        val started = mutableListOf<Int>()
        var replayable: List<Candidate> = emptyList()
        var playableChecks = 0
        val waits = mutableListOf<Long>()
        val release = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val availability = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        var playableNow: (Track) -> Boolean = { true }
        val player = EndlessPlayer(
            scope = scope,
            source = { asked++; candidates(it) },
            playable = { playableChecks++; playableNow(it) },
            snapshot = { state.value },
            addToQueue = { tracks ->
                added += tracks
                state.value = state.value.copy(queue = state.value.queue + tracks)
            },
            history = { ids -> stats.filterKeys { it in ids } },
            clockMs = { now },
            wallClockMs = { wall },
            random = Random(1),
            startAt = { started += it },
            replay = { replayable },
            availabilityChanges = availability,
            wait = { ms -> waits += ms; release.receive() },
        ).also { it.start(state) }

        suspend fun settle() = delay(80)
    }

    private fun rig(queueSize: Int, index: Int, endless: Boolean = true, playing: Boolean = true, body: suspend Rig.() -> Unit) = runBlocking<Unit> {
        val rig = Rig(CoroutineScope(coroutineContext + SupervisorJob()), queueSize, index, endless, playing)
        try {
            rig.body()
        } finally {
            rig.scope.cancel()
        }
    }

    private fun cands(vararg ids: String) = ids.map { Candidate(track("s:$it", artist = it), SuggestionTier.LOCAL) }

    /** The position changes four times a second; none of that is a reason to look at the disk for every song ahead. */
    @Test
    fun positionTicksDoNotRecheckTheSongsAhead() = rig(queueSize = 10, index = 0) {
        settle()
        val before = playableChecks
        repeat(40) { i -> state.value = state.value.copy(positionMs = 250L * (i + 1)); now += 10 }
        settle()
        assertEquals(before, playableChecks, "40 position ticks within a second looked at nothing")
    }

    /** What can be played changes without the queue changing (a server drops, a copy goes), and that is announced, not polled for. */
    @Test
    fun aSongAheadBecomingUnplayableIsNoticedWhenAvailabilityChanges() = rig(queueSize = 8, index = 0) {
        candidates = { cands("a", "b", "c", "d", "e") }
        settle()
        assertEquals(0, asked, "seven ahead, all playable")
        playableNow = { false }
        settle()
        assertEquals(0, asked, "nothing announced, so nothing looked at")
        availability.emit(Unit)
        settle()
        assertEquals(1, asked, "nothing ahead can be played any more: top up")
    }

    @Test
    fun addsAFullBatchWhenTheQueueRunsLow() = rig(queueSize = 4, index = 3) {
        candidates = { cands("a", "b", "c", "d", "e", "f", "g") }
        settle()
        assertEquals(1, asked)
        assertEquals(EndlessPlay.BATCH, added.single().size)
        assertEquals(4 + EndlessPlay.BATCH, state.value.queue.size)
    }

    @Test
    fun staysQuietWhileEnoughIsAheadOffOrNotPlaying() {
        rig(queueSize = 10, index = 0) { settle(); assertEquals(0, asked, "plenty ahead") }
        rig(queueSize = 4, index = 3, endless = false) { settle(); assertEquals(0, asked, "off") }
        rig(queueSize = 4, index = 3, playing = false) { settle(); assertEquals(0, asked, "not playing") }
    }

    @Test
    fun turningItOnTopsUpAtOnceAndOffStops() = rig(queueSize = 4, index = 3, endless = false) {
        candidates = { cands("a", "b", "c", "d", "e") }
        settle()
        assertEquals(0, asked)
        state.value = state.value.copy(endlessPlay = true)
        settle()
        assertEquals(1, asked)
        assertEquals(1, added.size)
    }

    @Test
    fun aSourceThatFindsNothingIsAskedOnlyOnceUntilTheBackoffPasses() = rig(queueSize = 4, index = 3) {
        candidates = { emptyList() }
        settle()
        assertEquals(1, asked)
        state.value = state.value.copy(positionMs = 1) // another state: still low, but it just missed
        settle()
        assertEquals(1, asked, "it waits")
        assertEquals(listOf(EndlessPlayGate.FIRST_BACKOFF_MS + 1), waits, "and sets one timer for the end of the wait, not a poll")
        now = EndlessPlayGate.FIRST_BACKOFF_MS
        release.send(Unit)
        settle()
        assertEquals(2, asked, "and tries again once the wait is over")
    }

    @Test
    fun whenNothingNewCanBePlayedItReplaysWhatHasPlayedInsteadOfStopping() = rig(queueSize = 4, index = 3) {
        candidates = { emptyList() }
        // q0..q2 already played; q3 is the song playing now, so it is never replayed back to back.
        replayable = state.value.queue.map { Candidate(it, SuggestionTier.LOCAL) } + cands("d1", "d2")
        settle()
        val ids = added.single().map { it.id }
        assertTrue(ids.isNotEmpty(), "it added something to play")
        assertTrue("s:q3" !in ids, "not the song that is playing")
        assertTrue(ids.all { it in replayable.map { c -> c.track.id } }, "only songs that can be replayed")
    }

    @Test
    fun newSongsAreStillPreferredToReplays() = rig(queueSize = 4, index = 3) {
        candidates = { cands("n1", "n2", "n3", "n4", "n5") }
        replayable = state.value.queue.map { Candidate(it, SuggestionTier.LOCAL) }
        settle()
        assertTrue(added.single().all { it.id.startsWith("s:n") }, "replays are only the fallback")
    }

    @Test
    fun aSourceThatThrowsIsAMissNotACrash() = rig(queueSize = 4, index = 3) {
        candidates = { error("server down") }
        settle()
        assertEquals(1, asked)
        assertTrue(added.isEmpty())
        state.value = state.value.copy(positionMs = 1)
        settle()
        assertEquals(1, asked)
    }

    @Test
    fun songsChosenForAQueueThatHasSinceBeenReplacedAreDropped() = rig(queueSize = 4, index = 3) {
        val release = CompletableDeferred<Unit>()
        candidates = { release.await(); cands("a", "b", "c", "d", "e") }
        settle()
        // The person plays something else while the source is still thinking.
        state.value = state.value.copy(queue = listOf(track("s:other")), currentIndex = 0)
        release.complete(Unit)
        settle()
        assertTrue(added.isEmpty(), "what was chosen was for the old queue")
    }

    @Test
    fun whatItAddedIsNotSuggestedAgainAfterItLeavesTheQueue() = rig(queueSize = 4, index = 3) {
        candidates = { cands("a", "b", "c", "d", "e", "f") }
        settle()
        val first = added.single().map { it.id }.toSet()
        // The queue is cleared down to one song and a later top-up is due.
        state.value = state.value.copy(queue = listOf(track("s:z")), currentIndex = 0)
        now = EndlessPlayGate.MIN_SPACING_MS
        state.value = state.value.copy(positionMs = 5)
        settle()
        withTimeout(2_000) { while (added.size < 2) delay(5) }
        assertTrue(added[1].none { it.id in first }, "second batch ${added[1].map { it.id }} repeats $first")
    }

    @Test
    fun aSongHeardJustNowIsLeftToTheEndOfTheBatch() = rig(queueSize = 4, index = 3) {
        candidates = { cands("a", "b", "c", "d", "e", "f") }
        stats = mapOf("s:a" to PlayStat(40, wall - 60_000L)) // the most played, a minute ago
        settle()
        assertEquals(EndlessPlay.BATCH, added.single().size)
        assertTrue("s:a" !in added.single().map { it.id }, "six candidates for five places: the one just heard is the one left out")
    }

    // ---- the library's candidates plus the server's ----

    @Test
    fun whenTheQueueHasStoppedOnASongThatCannotPlayRescueAddsSongsAndStartsTheFirst() = rig(queueSize = 1, index = 0, playing = false) {
        candidates = { cands("a", "b", "c") }
        settle()
        assertEquals(0, asked, "a stopped queue is not grown on its own")
        player.rescue()
        settle()
        assertEquals(1, asked)
        assertEquals(listOf(1), started, "the first added song starts")
        assertEquals(1 + 3, state.value.queue.size)
    }

    @Test
    fun rescueDoesNothingWithEndlessPlayOff() = rig(queueSize = 1, index = 0, endless = false, playing = false) {
        candidates = { cands("a") }
        player.rescue()
        settle()
        assertEquals(0, asked)
        assertEquals(emptyList<Int>(), started)
    }

    private fun source(vararg ids: String, tier: SuggestionTier) = SuggestionSource { ids.map { Candidate(track("s:$it"), tier) } }

    @Test
    fun bothSourcesAreCombinedWhenTheServerAnswers() = runBlocking<Unit> {
        val got = combinedSource(source("a", "b", tier = SuggestionTier.LOCAL), source("c", tier = SuggestionTier.SIMILAR_SONGS), 1_000).candidates(emptyList())
        assertEquals(listOf("s:a", "s:b", "s:c"), got.map { it.track.id })
    }

    @Test
    fun aSlowServerCostsOnlyTheWaitAndNeverTheLocalSongs() = runBlocking<Unit> {
        val slow = SuggestionSource { delay(5_000); listOf(Candidate(track("s:late"), SuggestionTier.SIMILAR_SONGS)) }
        val started = System.nanoTime()
        val got = combinedSource(source("a", tier = SuggestionTier.LOCAL), slow, 100).candidates(emptyList())
        assertEquals(listOf("s:a"), got.map { it.track.id })
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000, "did not wait for the slow server")
    }

    @Test
    fun aFailingServerLeavesTheLocalSongs() = runBlocking<Unit> {
        val broken = SuggestionSource { error("server down") }
        assertEquals(listOf("s:a"), combinedSource(source("a", tier = SuggestionTier.LOCAL), broken, 1_000).candidates(emptyList()).map { it.track.id })
    }
}
