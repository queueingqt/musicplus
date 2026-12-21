package com.musicplus.app.data.playback

import com.musicplus.app.PlaybackState
import com.musicplus.app.RepeatMode
import com.musicplus.app.Track
import com.musicplus.app.data.FetchGate
import com.thelightphone.sdk.audio.LightAudioError
import com.thelightphone.sdk.audio.LightAudioErrorKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The queue and the player under one owner, tested through the queue's interface with a fake player and fake sources. */
class PlayQueueTest {
    private class Harness(val scope: CoroutineScope, readyAfterMs: Long = 15) {
        val player = FakePlayer(scope, readyAfterMs = readyAfterMs)
        val sources = FakeSources()
        var playable: (Track) -> Boolean = { true }
        val notes = mutableListOf<String>()
        var newPlays = 0
        var checkpoints = 0
        val rechecked = mutableListOf<String>()
        var onRecheck: () -> Unit = {}
        val queue = PlayQueue(
            player, sources, scope,
            isPlayable = { playable(it) }, notify = { notes += it }, onNewPlay = { newPlays++ }, checkpoint = { checkpoints++ },
            recheckServer = { rechecked += it; onRecheck() },
            timing = FAST,
        ).also { it.restoreFinished() }

        suspend fun until(condition: () -> Boolean) = withTimeout(15_000) { while (!condition()) delay(2) }

        /** The start song is playing and the rest of the queue has been handed over and has settled. */
        suspend fun settled(songs: Int) {
            until { player.held.size == songs && queue.snapshot().isPlaying }
            delay(60)
        }
    }

    private fun run(readyAfterMs: Long = 15, body: suspend Harness.() -> Unit) = runBlocking<Unit> {
        val harness = Harness(CoroutineScope(coroutineContext + SupervisorJob()), readyAfterMs)
        try {
            harness.body()
        } finally {
            harness.scope.cancel()
        }
    }

    private fun track(n: Int, id: String = "a:$n", title: String = "t$n", albumId: String? = null) = Track(
        id = id, title = title, albumId = albumId, albumName = null, artistId = null, artistName = null, trackNumber = null,
        durationSec = 200, coverArtId = null, isFavorite = false, downloadStatus = null, localFilePath = null,
    )

    private fun tracks(count: Int) = List(count) { track(it) }

    private val PlaybackState.titles get() = queue.map { it.title }

    // ---- playing ----

    @Test
    fun aSingleSongIsGivenToThePlayerAndPlays() = run {
        queue.play(tracks(1), 0)
        assertEquals(listOf("t0"), player.heldTitles)
        val s = queue.snapshot()
        assertTrue(s.isPlaying)
        assertFalse(s.isLoading)
        assertEquals(0, s.currentIndex)
        delay(80)
        assertEquals(1, player.count("setMediaQueue"), "a lone song that is a file is not handed over again")
    }

    @Test
    fun aLongerQueueStartsWithOneSongAndIsHandedOverWholeKeepingThePosition() = run {
        sources.queueLatencyMs = 40
        queue.play(tracks(5), 2)
        assertEquals(listOf("t2"), player.heldTitles, "only the starting song first, so audio begins at once")
        assertEquals(2, queue.snapshot().currentIndex, "the screen shows the queue's index, not the player's 0")
        player.playFor(5_000)
        settled(5)
        assertEquals(tracks(5).map { it.title }, player.heldTitles)
        assertEquals(1, player.count("setMediaQueue"), "the playing song was never swapped out: ${player.calls}")
        assertEquals(listOf("addMediaItems(1, 1)", "addMediaItems(2, 1)", "addMediaItems(0, 2)"), player.calls.filter { it.startsWith("add") }, "the rest went in around it")
        assertTrue(player.calls.none { it.startsWith("seekTo") }, "nothing to put back: ${player.calls}")
        val s = queue.snapshot()
        assertEquals(2, s.currentIndex)
        assertEquals(5_000L, s.positionMs)
        assertTrue(s.isPlaying)
    }

    @Test
    fun theRestOfTheQueueIsFilledInAroundTheSongThatIsPlaying() = run {
        sources.queueLatencyMs = 40
        queue.play(tracks(5), 2)
        player.playFor(5_000)
        settled(5)
        assertEquals(listOf("pause", "setMediaQueue(1, 0)", "play", "addMediaItems(1, 1)", "addMediaItems(2, 1)", "addMediaItems(0, 2)"), player.calls.toList(), "one swap at the start, none after; the next songs one by one as they arrive")
        assertEquals(tracks(5).map { it.title }, player.heldTitles)
        assertEquals(2, queue.snapshot().currentIndex)
        assertEquals(5_000L, queue.snapshot().positionMs, "the song never stopped, so there is no position to put back")
        assertTrue(queue.snapshot().isPlaying)
    }

    @Test
    fun aSongAboutToEndStillHasTheRestFilledInAroundItWithoutASwap() = run {
        sources.queueLatencyMs = 40
        queue.play(tracks(5), 2)
        player.playFor(199_000) // the songs after it go in at once, and a song that ends first just carries on into them
        settled(5)
        assertEquals(1, player.count("setMediaQueue"), "never swapped: ${player.calls}")
        assertEquals(tracks(5).map { it.title }, player.heldTitles)
    }

    @Test
    fun aPlayThatStartedFromASmallCopyIsNeverSwappedAndFetchesTheRealOneForNextTime() = run {
        sources.lowQualityStart = true
        sources.queueLatencyMs = 40
        queue.play(tracks(4), 1)
        settled(4)
        assertEquals(listOf("a:1"), sources.fullFetches.toList(), "the real file is fetched for the next play")
        assertEquals(1, player.count("setMediaQueue"), "the small copy plays to the end of the song, no swap: ${player.calls}")
        assertTrue(queue.snapshot().canSeek, "a file, so it seeks")
        assertEquals(tracks(4).map { it.title }, player.heldTitles)
    }

    @Test
    fun aSongThatStartsAsAStreamPlaysToItsEndAsOneAndTheRestGoesInAroundIt() = run {
        sources.streamStart = true
        sources.queueLatencyMs = 40
        queue.play(tracks(5), 2)
        player.playFor(5_000)
        settled(5)
        val calls = player.calls.toList()
        assertEquals(1, calls.count { it.startsWith("setMediaQueue") }, "the stream is never swapped onto a file: $calls")
        assertTrue(calls.none { it.startsWith("seekTo") }, "$calls")
        assertEquals(tracks(5).map { it.title }, player.heldTitles)
        assertEquals(2, queue.snapshot().currentIndex)
        assertTrue(!queue.snapshot().canSeek, "a stream has no length to seek in")
    }

    @Test
    fun aLoneStreamedSongIsLeftAloneToo() = run {
        sources.streamStart = true
        queue.play(tracks(1), 0)
        player.playFor(2_000)
        settled(1)
        assertEquals(1, player.count("setMediaQueue"), player.calls.toString())
    }

    @Test
    fun theNextSongsGoInOneByOneAsTheyArriveNotAllWhenTheSlowestHas() = run {
        sources.songLatencyMs = mapOf("a:3" to 30L, "a:4" to 400L)
        queue.play(tracks(5), 2)
        until { player.held.size == 2 }
        assertEquals(listOf("t2", "t3"), player.heldTitles, "the next song is in before the one after it has arrived")
        assertEquals(2, queue.snapshot().currentIndex, "shown on the song that is playing, though the player holds only part of the queue")
        until { player.held.size == 5 }
        assertEquals(tracks(5).map { it.title }, player.heldTitles)
        assertEquals(1, player.count("setMediaQueue"))
    }

    @Test
    fun aSongThatCannotBeGotDuringAPlayIsLeftOutAndAddedLaterInPlace() = run {
        sources.failSongs += "a:3"
        queue.play(tracks(5), 2)
        until { player.held.size == 4 }
        assertEquals(listOf("t0", "t1", "t2", "t4"), player.heldTitles)
        assertEquals(player.heldTitles, queue.snapshot().titles)
        assertEquals(2, queue.snapshot().currentIndex)
        sources.failSongs.clear()
        until { player.held.size == 5 }
        assertEquals(listOf("t0", "t1", "t2", "t4", "t3"), player.heldTitles)
        assertEquals(1, player.count("setMediaQueue"))
    }

    /** #47: the icon and the index must not move through the hand-over (the icon used to go PAUSE, PLAY, PAUSE, PLAY, PAUSE). */
    @Test
    fun nothingOnScreenMovesThroughTheHandOver() = run {
        sources.queueLatencyMs = 30
        val seen = mutableListOf<PlaybackState>()
        scope.launch { queue.state.collect { seen += it } }
        queue.play(tracks(5), 2)
        settled(5)
        val fromPlaying = seen.dropWhile { !it.isPlaying }
        assertTrue(fromPlaying.isNotEmpty())
        assertTrue(fromPlaying.all { it.isPlaying }, "the play/pause icon never left playing")
        val once = seen.filter { it.queue.isNotEmpty() }
        assertTrue(once.all { it.currentIndex == 2 }, "the index never left the song that was tapped: ${once.map { it.currentIndex }.distinct()}")
    }

    @Test
    fun aStreamingStartHoldsBackTheQueueUntilAudioIsFlowing() = run(readyAfterMs = 10_000) {
        sources.streamStart = true
        queue.play(tracks(5), 0)
        delay(120)
        assertTrue(sources.queueCalls.isEmpty(), "fetching the queue beside a stream that has not started starved it for 95 s on the phone")
        until { sources.queueCalls.isNotEmpty() }
    }

    @Test
    fun aSongThatCannotBePlayedIsSkippedForTheNextThatCan() = run {
        playable = { it.id != "a:0" }
        queue.play(tracks(3), 0)
        assertEquals(listOf("t1"), player.swaps.first(), "the first song that can be played is the one started")
        assertEquals(1, queue.snapshot().currentIndex)
        assertEquals(1, notes.size)
        assertTrue("Skipped" in notes.single())
    }

    @Test
    fun aSongThatLooksUnreachableIsTriedAgainOnTapAndPlaysIfItsServerAnswers() = run {
        playable = { false }
        onRecheck = { playable = { true } } // the VPN is back: the ping got an answer
        queue.play(tracks(3), 0)
        assertEquals(listOf("a"), rechecked)
        assertEquals(listOf("t0"), player.swaps.first(), "the song that was tapped is the one started")
        assertEquals(0, queue.snapshot().currentIndex)
        assertTrue(notes.isEmpty(), "nothing was skipped")
    }

    @Test
    fun aSongWhoseServerStillDoesNotAnswerIsSkippedAfterTheRecheck() = run {
        playable = { it.id != "a:0" }
        queue.play(tracks(3), 0)
        assertEquals(listOf("a"), rechecked)
        assertEquals(1, queue.snapshot().currentIndex)
        assertTrue("Skipped" in notes.single())
    }

    @Test
    fun aFailedStartSaysWhyLeavesNothingLoadedAndPressingPlayTriesAgain() = run {
        sources.failStart = IOException("connection reset")
        queue.play(tracks(3), 0)
        val s = queue.snapshot()
        assertTrue(s.errorMessage!!.contains("Load failed"))
        assertFalse(s.isLoading)
        assertEquals(0, player.count("setMediaQueue"))
        sources.failStart = null
        queue.togglePlayPause()
        until { player.heldTitles == listOf("t0") }
        assertNull(queue.snapshot().errorMessage, "a new play clears the old failure")
    }

    @Test
    fun aNewPlayWhileTheFirstIsStillResolvingLeavesOnlyTheNewOne() = run {
        sources.startLatencyMs = 80
        queue.playAsync(tracks(3), 0)
        queue.playAsync(List(3) { track(it, id = "b:$it", title = "b$it") }, 1)
        settled(3)
        assertEquals(listOf("b1"), player.swaps.first(), "the first play never reached the player")
        assertTrue(player.swaps.flatten().all { it.startsWith("b") }, "nothing of the first play: ${player.swaps}")
        val s = queue.snapshot()
        assertEquals("b:1", s.currentTrack?.id)
        assertFalse(s.isLoading)
        assertEquals(2, newPlays)
    }

    // ---- a queue restored from disk ----

    private fun restored(count: Int, index: Int, positionMs: Long = 42_000) =
        RestoredPlayback(tracks(count), index, positionMs, shuffle = false, repeatMode = RepeatMode.OFF)

    /** Editing a queue nobody has started used to load all of it into the player, and to read the player's stale index 0 as the playing song. */
    @Test
    fun editingARestoredQueueDoesNotTouchThePlayerAndKeepsTheRestoredSong() = run {
        queue.restore(restored(5, index = 3))
        assertEquals(3, queue.snapshot().currentIndex)
        queue.removeAt(1)
        assertEquals(5, queue.snapshot().queue.size, "only upcoming songs can be removed")
        queue.removeAt(4)
        assertEquals(4, queue.snapshot().queue.size)
        assertEquals(3, queue.snapshot().currentIndex)
        queue.clear()
        assertEquals(listOf("t3"), queue.snapshot().titles)
        assertEquals(0, queue.snapshot().currentIndex)
        delay(60)
        assertEquals(emptyList(), player.calls.toList(), "the player was never touched")
        assertTrue(sources.queueCalls.isEmpty() && sources.startCalls.isEmpty(), "nothing was fetched")
        assertNull(queue.saveable())
    }

    @Test
    fun aRestoredQueueIsNotLoadingItIsWaitingForPlay() = run {
        queue.restore(restored(3, index = 1))
        val s = queue.snapshot()
        assertFalse(s.isLoading, "#63: it used to read as loading")
        assertFalse(s.isPlaying)
        assertEquals(0L, s.positionMs)
        assertNull(queue.albumArtHint.value, "a saved hint cannot say which song it was for, so none is restored (#77)")
    }

    @Test
    fun pressingPlayOnARestoredQueuePlaysTheRestoredSongAndSeeksToTheSavedPosition() = run {
        queue.restore(restored(4, index = 2, positionMs = 42_000))
        queue.togglePlayPause()
        until { "seekTo(42000)" in player.calls }
        settled(4)
        assertEquals(listOf("t2"), player.swaps.first(), "the restored song is the one that starts")
        assertEquals(42_000L, queue.snapshot().positionMs)
        assertEquals(2, queue.snapshot().currentIndex)
    }

    // ---- editing a queue that is playing ----

    @Test
    fun addingSongsPutsThemAtTheEndWithoutTouchingTheSongThatIsPlaying() = run {
        queue.play(tracks(3), 1)
        settled(3)
        player.playFor(20_000)
        val rebuilds = player.count("setMediaQueue")
        val calledBefore = player.calls.size
        queue.addToQueue(listOf(track(3), track(4)))
        until { player.held.size == 5 }
        delay(60)
        assertEquals(tracks(5).map { it.title }, player.heldTitles)
        assertEquals(rebuilds, player.count("setMediaQueue"), "an add is not a new list for the player: ${player.calls}")
        assertEquals(
            listOf("addMediaItems(2147483647, 1)", "addMediaItems(2147483647, 1)"),
            player.calls.drop(calledBefore),
            "only the adds were said to the player, one song at a time as each is ready",
        )
        val s = queue.snapshot()
        assertEquals(1, s.currentIndex)
        assertEquals(20_000L, s.positionMs)
        assertTrue(s.isPlaying)
    }

    @Test
    fun removingTheUpcomingSongsWhileAnAddIsUnderWayWaitsForItInsteadOfRebuildingThePlayer() = run {
        queue.play(tracks(3), 1)
        settled(3)
        player.playFor(20_000)
        val rebuilds = player.count("setMediaQueue")
        sources.queueLatencyMs = 150
        queue.addToQueue(listOf(track(3), track(4)))
        var done = false
        queue.removeUpcomingWhenSettled(then = { done = true })
        until { done }
        delay(60)
        assertEquals(tracks(2).map { it.title }, player.heldTitles, "only the playing song and the ones before it are left")
        assertEquals(rebuilds, player.count("setMediaQueue"), "the player was not handed a whole new list: ${player.calls}")
        assertTrue(queue.snapshot().isPlaying)
    }

    /** The position used to be read before the queue was resolved, so a slow resolve replayed the stretch that had played meanwhile. */
    /** Issue #23: removing and moving songs is told to the player as removals and moves, so the song that is playing is never rebuilt. */
    @Test
    fun aRunOfEditsIsAppliedInPlaceAndThePlayerIsNeverRebuilt() = run {
        queue.play(tracks(6), 0)
        settled(6)
        player.playFor(30_000)
        val rebuilds = player.count("setMediaQueue")
        val callsBefore = player.calls.size
        queue.removeAt(5)
        queue.removeAt(4)
        queue.move(1, 1)
        until { player.heldTitles == listOf("t0", "t2", "t1", "t3") }
        delay(60)
        assertEquals(queue.snapshot().titles, player.heldTitles, "the player holds exactly the queue that is shown")
        assertEquals(rebuilds, player.count("setMediaQueue"), "no new list: ${player.calls}")
        assertFalse(player.calls.drop(callsBefore).any { !it.startsWith("removeMediaItem") && !it.startsWith("moveMediaItem") }, "only removals and moves: ${player.calls}")
        val s = queue.snapshot()
        assertEquals(0, s.currentIndex)
        assertEquals(30_000L, s.positionMs)
        assertTrue(s.isPlaying)
    }

    @Test
    fun editsBeforeThePlayingSongKeepItPlayingAtItsNewIndex() = run {
        queue.play(tracks(5), 3)
        settled(5)
        player.playFor(10_000)
        queue.clear()
        until { player.held.size == 1 }
        delay(60)
        assertEquals(listOf("t3"), player.heldTitles)
        assertEquals(0, queue.snapshot().currentIndex)
        assertEquals(10_000L, queue.snapshot().positionMs)
        assertEquals(1, player.count("setMediaQueue") , "only the start: ${player.calls}")
        assertTrue(queue.snapshot().isPlaying)
    }

    @Test
    fun aSongThatCannotBeFetchedIsNotAddedAndTheQueueShownIsTheOneThePlayerHolds() = run {
        queue.play(tracks(4), 0)
        settled(4)
        sources.failQueue = IOException("no route")
        queue.addToQueue(listOf(track(4)))
        until { queue.snapshot().errorMessage != null }
        assertEquals(4, queue.snapshot().queue.size, "the queue that is shown is the one the player holds")
        assertEquals(4, player.held.size)
        assertTrue(queue.snapshot().errorMessage!!.contains("Add failed"))
    }

    @Test
    fun oneStalledSongDoesNotThrowAwayTheOnesThatArrivedAndIsAddedWhenItCan() = run {
        queue.play(tracks(2), 0)
        settled(2)
        sources.failSongs += "a:3"
        queue.addToQueue(listOf(track(2), track(3), track(4)))
        until { player.held.size == 4 }
        assertEquals(listOf("t0", "t1", "t2", "t4"), player.heldTitles, "the songs that arrived are in, in order, and the stalled one is not")
        assertEquals(player.heldTitles, queue.snapshot().titles, "the queue shown is the one the player holds")
        assertNull(queue.snapshot().errorMessage, "nothing is said while it is being retried")
        sources.failSongs.clear()
        until { player.held.size == 5 }
        assertEquals(listOf("t0", "t1", "t2", "t4", "t3"), player.heldTitles)
        assertNull(queue.snapshot().errorMessage)
    }

    @Test
    fun aSongThatNeverArrivesIsGivenUpAfterTheRetriesWithOnePlainLineThatThenGoes() = run {
        queue.play(tracks(2), 0)
        settled(2)
        sources.failSongs += "a:2"
        queue.addToQueue(listOf(track(2)))
        until { queue.snapshot().errorMessage != null }
        val line = queue.snapshot().errorMessage!!
        assertTrue(line.startsWith("Add failed: connection dropped"), line)
        assertEquals(2, player.held.size)
        assertEquals(2, queue.snapshot().queue.size)
        until { queue.snapshot().errorMessage == null }
    }

    @Test
    fun theConnectionComingBackAddsTheStalledSongsAtOnce() = run {
        queue.play(tracks(2), 0)
        settled(2)
        sources.failSongs += "a:2"
        queue.addToQueue(listOf(track(2)))
        until { sources.queueCalls.size >= 2 }
        sources.failSongs.clear()
        queue.retryAppendsNow()
        until { player.held.size == 3 }
        assertEquals(tracks(3).map { it.title }, player.heldTitles)
    }

    @Test
    fun aStalledSongWhoseServerIsStillMarkedDownIsNotAddedAsADeadEntryButWaitsForTheServer() = run {
        queue.play(tracks(2), 0)
        settled(2)
        sources.failSongs += "a:2"
        queue.addToQueue(listOf(track(2)))
        until { sources.queueCalls.size >= 2 }
        sources.failSongs.clear()
        playable = { it.title != "t2" } // the server is still marked unreachable when the connection comes back
        val calls = sources.queueCalls.size
        queue.retryAppendsNow()
        delay(150)
        assertEquals(calls, sources.queueCalls.size, "not tried while its server is marked down")
        assertEquals(2, player.held.size)
        playable = { true } // the server's own recheck has answered
        until { player.held.size == 3 }
        assertEquals(tracks(3).map { it.title }, player.heldTitles)
    }

    @Test
    fun aPlayWhereOneSongCannotBeGotHandsOverTheRestAndAddsItLaterWithoutAPause() = run {
        sources.failSongs += "a:2"
        queue.play(tracks(5), 0)
        until { player.held.size == 4 }
        assertEquals(listOf("t0", "t1", "t3", "t4"), player.heldTitles)
        assertEquals(player.heldTitles, queue.snapshot().titles, "what is shown is what the player holds")
        assertNull(queue.snapshot().errorMessage, "nothing is said while it is retried")
        assertEquals(1, player.count("setMediaQueue"), "only the start: the others were filled in around the playing song, no swap")
        sources.failSongs.clear()
        until { player.held.size == 5 }
        assertEquals(listOf("t0", "t1", "t3", "t4", "t2"), player.heldTitles)
        assertEquals(1, player.count("setMediaQueue"))
    }

    @Test
    fun twoAddsInARowBothArriveInOrderAndNeitherRebuildsThePlayer() = run {
        queue.play(tracks(2), 0)
        settled(2)
        sources.queueLatencyMs = 40
        val rebuilds = player.count("setMediaQueue")
        queue.addToQueue(listOf(track(2)))
        queue.addToQueue(listOf(track(3), track(4)))
        until { player.held.size == 5 }
        assertEquals(tracks(5).map { it.title }, player.heldTitles)
        assertEquals(tracks(5).map { it.title }, queue.snapshot().titles)
        assertEquals(rebuilds, player.count("setMediaQueue"))
    }

    @Test
    fun anotherEditWhileAnAddIsStillResolvingHandsOverTheWholeListWhichHoldsIt() = run {
        queue.play(tracks(3), 0)
        settled(3)
        sources.queueLatencyMs = 80
        queue.addToQueue(listOf(track(3)))
        delay(20)
        queue.removeAt(1)
        until { player.heldTitles == listOf("t0", "t2", "t3") }
        delay(150)
        assertEquals(listOf("t0", "t2", "t3"), player.heldTitles, "the add that was cancelled is in the list handed over, once")
        assertEquals(queue.snapshot().titles, player.heldTitles)
    }

    @Test
    fun anEditWhileTheRestOfTheQueueIsStillBeingFetchedReplacesThatHandOver() = run {
        sources.queueLatencyMs = 80
        queue.play(tracks(5), 0)
        queue.removeAt(4)
        until { player.swaps.size == 2 }
        delay(150)
        assertEquals(2, player.swaps.size, "the superseded hand-over never reached the player")
        assertEquals(4, player.held.size)
    }

    @Test
    fun clearingKeepsOnlyTheSongThatIsPlaying() = run {
        queue.play(tracks(5), 2)
        settled(5)
        queue.clear()
        until { player.held.size == 1 }
        delay(60)
        assertEquals(listOf("t2"), queue.snapshot().titles)
        assertEquals(0, queue.snapshot().currentIndex)
        assertTrue(queue.snapshot().isPlaying)
    }

    // ---- removing the song that is playing ----

    @Test
    fun clearingThenRemovingThePlayingSongEmptiesTheQueue() = run {
        queue.play(tracks(4), 1)
        settled(4)
        queue.clear()
        until { player.held.size == 1 }
        delay(60)
        queue.removePlaying()
        assertTrue(queue.snapshot().queue.isEmpty(), "the song Clear queue left behind can be removed")
        assertFalse(queue.snapshot().isPlaying, "and nothing plays")
        assertNull(queue.saveable(), "an empty queue has nothing to save")
    }

    @Test
    fun removingThePlayingSongPlaysTheOneThatFollowedIt() = run {
        queue.play(tracks(4), 1)
        settled(4)
        queue.removePlaying()
        until { queue.snapshot().titles == listOf("t0", "t2", "t3") && queue.snapshot().isPlaying }
        assertEquals("t2", queue.snapshot().currentTrack?.title)
        assertEquals(1, queue.snapshot().currentIndex)
    }

    @Test
    fun removingThePlayingSongWhilePausedStartsNothing() = run {
        queue.play(tracks(3), 0)
        settled(3)
        queue.togglePlayPause()
        until { !queue.snapshot().isPlaying }
        queue.removePlaying()
        delay(150)
        assertEquals(listOf("t1", "t2"), queue.snapshot().titles)
        assertEquals("t1", queue.snapshot().currentTrack?.title, "left on the song that followed")
        assertFalse(queue.snapshot().isPlaying, "removing a song never starts music by itself")
    }

    @Test
    fun removingTheLastSongStopsAndLeavesTheQueueOnItsNewLastSong() = run {
        queue.play(tracks(3), 2)
        settled(3)
        queue.removePlaying()
        delay(150)
        assertEquals(listOf("t0", "t1"), queue.snapshot().titles)
        assertEquals("t1", queue.snapshot().currentTrack?.title)
        assertFalse(queue.snapshot().isPlaying, "nothing follows it, so nothing plays")
    }

    @Test
    fun removingThePlayingSongKeepsTheModes() = run {
        queue.play(tracks(1), 0)
        settled(1)
        queue.setShuffle(true)
        queue.setEndlessPlay(true)
        queue.removePlaying()
        val s = queue.snapshot()
        assertTrue(s.queue.isEmpty())
        assertTrue(s.shuffle && s.endlessPlay, "emptying the queue is not turning the modes off")
    }

    @Test
    fun removingFromAnEmptyQueueDoesNothing() = run {
        queue.removePlaying()
        assertTrue(queue.snapshot().queue.isEmpty())
    }

    @Test
    fun theSongsNextToThePlayingOneSwapPastItWhichKeepsPlaying() = run {
        queue.play(tracks(5), 2)
        settled(5)
        queue.removeAt(2) // the playing song: not removable this way
        queue.removeAt(1) // already played
        queue.move(2, 1) // the playing song itself: not moved
        assertEquals(tracks(5).map { it.title }, queue.snapshot().titles)
        queue.move(1, 1) // t1 swaps past the playing t2
        until { queue.snapshot().titles == listOf("t0", "t2", "t1", "t3", "t4") }
        delay(60)
        assertEquals("t2", queue.snapshot().currentTrack?.title, "the same song is still the one playing")
        assertEquals(1, queue.snapshot().currentIndex)
        assertEquals(queue.snapshot().titles, player.heldTitles)
    }

    @Test
    fun aFavoriteIsPatchedInTheQueueWithoutTouchingThePlayer() = run {
        queue.play(tracks(3), 0)
        settled(3)
        val before = player.calls.size
        queue.updateFavorite("a:1", true)
        assertTrue(queue.snapshot().queue[1].isFavorite)
        assertEquals(before, player.calls.size)
    }

    @Test
    fun aPersonsPauseDuringAHandOverIsNotResumedOver() = run {
        queue.play(tracks(4), 0)
        settled(4)
        sources.queueLatencyMs = 30
        val swaps = player.swaps.size
        queue.removeAt(3)
        until { player.swaps.size == swaps + 1 }
        queue.togglePlayPause()
        delay(200)
        assertFalse(queue.snapshot().isPlaying)
        assertTrue(player.calls.lastIndexOf("pause") > player.calls.lastIndexOf("play"), "no play after the pause: ${player.calls}")
    }

    // ---- shuffle and repeat ----

    @Test
    fun shufflingPutsThePlayingSongFirstAndTurningItOffRestoresTheOrder() = run {
        queue.play(tracks(6), 3)
        settled(6)
        val rebuilds = player.count("setMediaQueue")
        queue.setShuffle(true)
        delay(120)
        val shuffled = queue.snapshot()
        assertEquals("t3", shuffled.queue.first().title)
        assertEquals(0, shuffled.currentIndex)
        assertEquals(tracks(6).map { it.title }.toSet(), shuffled.titles.toSet())
        assertEquals(shuffled.titles, player.heldTitles)

        queue.setShuffle(false)
        delay(120)
        assertEquals(tracks(6).map { it.title }, queue.snapshot().titles)
        assertEquals(tracks(6).map { it.title }, player.heldTitles)
        assertEquals(3, queue.snapshot().currentIndex)
        assertTrue(queue.snapshot().isPlaying)
        assertEquals(rebuilds, player.count("setMediaQueue"), "shuffling reorders in place; the song that is playing is not rebuilt: ${player.calls}")
    }

    @Test
    fun repeatOneAndShuffleExcludeEachOther() = run {
        queue.play(tracks(3), 0)
        settled(3)
        queue.setRepeatMode(RepeatMode.REPEAT_TRACK)
        queue.setShuffle(true)
        assertEquals(RepeatMode.OFF, queue.snapshot().repeatMode)
        assertTrue(queue.snapshot().shuffle)
        queue.setRepeatMode(RepeatMode.REPEAT_TRACK)
        assertFalse(queue.snapshot().shuffle)
        assertEquals(RepeatMode.REPEAT_TRACK, queue.snapshot().repeatMode)
    }

    @Test
    fun endlessPlayAndRepeatExcludeEachOtherButShuffleStays() = run {
        queue.play(tracks(3), 0)
        settled(3)
        queue.setRepeatMode(RepeatMode.REPEAT_QUEUE)
        queue.setShuffle(true)
        queue.setEndlessPlay(true)
        assertTrue(queue.snapshot().endlessPlay)
        assertEquals(RepeatMode.OFF, queue.snapshot().repeatMode, "switching it on turns repeat off")
        assertTrue(queue.snapshot().shuffle, "shuffle is compatible with it")
        queue.setRepeatMode(RepeatMode.REPEAT_QUEUE)
        assertFalse(queue.snapshot().endlessPlay, "choosing a repeat mode turns it off")
        assertEquals(RepeatMode.REPEAT_QUEUE, queue.snapshot().repeatMode)
        queue.setEndlessPlay(true)
        queue.setRepeatMode(RepeatMode.OFF)
        assertTrue(queue.snapshot().endlessPlay, "repeat off is not a choice of repeat")
    }

    @Test
    fun endlessPlayIsCheckpointedWhenItChanges() = run {
        queue.play(tracks(2), 0)
        settled(2)
        val before = checkpoints
        queue.setEndlessPlay(true)
        assertEquals(before + 1, checkpoints)
        queue.setEndlessPlay(true)
        assertEquals(before + 1, checkpoints, "no change, nothing to save")
        assertEquals(true, queue.saveable()?.endlessPlay)
    }

    // ---- moving between songs ----

    @Test
    fun nextOnTheLastSongWrapsToTheStartUnderRepeatAll() = run {
        queue.setRepeatMode(RepeatMode.REPEAT_QUEUE)
        queue.play(tracks(3), 2)
        settled(3)
        queue.skipToNext()
        until { player.swaps.size == 3 }
        assertEquals(listOf("t0"), player.swaps[2], "started again from the first song")
        assertEquals(0, player.count("skipToNext"))
    }

    @Test
    fun previousOnTheFirstSongWrapsToTheLastUnderRepeatAll() = run {
        queue.setRepeatMode(RepeatMode.REPEAT_QUEUE)
        queue.play(tracks(3), 0)
        settled(3)
        queue.skipToPrevious()
        until { player.swaps.lastOrNull() == listOf("t2") } // the songs now arrive one by one, so the count of states is not fixed
        assertEquals(listOf("t2"), player.swaps.last())
    }

    @Test
    fun previousOnTheFirstSongGoesBackToItsStartAtAnyPoint() = run {
        queue.play(tracks(3), 0)
        settled(3)
        player.playFor(1_000)
        queue.skipToPrevious()
        assertTrue("seekTo(0)" in player.calls, "the first song has no song before it: previous restarts it")
        assertEquals(0, player.count("skipToPrevious"))
    }

    @Test
    fun previousWellIntoASongInTheMiddleRestartsItEvenWithTheWholeQueueLoaded() = run {
        queue.play(tracks(3), 1)
        settled(3)
        player.playFor(5_000)
        queue.skipToPrevious()
        assertTrue("seekTo(0)" in player.calls)
        assertEquals(0, player.count("skipToPrevious"))
    }

    @Test
    fun nextAndPreviousInTheMiddleAreThePlayersOwn() = run {
        queue.play(tracks(3), 1)
        settled(3)
        queue.skipToNext()
        assertEquals(1, player.count("skipToNext"))
        queue.skipToPrevious()
        assertEquals(1, player.count("skipToPrevious"))
    }

    /** While only the starting song is in the player its own skip has nothing to skip to (a minute or more on a weak link): "next" did nothing. */
    @Test
    fun nextWhileOnlyTheStartingSongIsLoadedPlaysTheNextSong() = run {
        sources.queueLatencyMs = 300
        queue.play(tracks(5), 0)
        queue.skipToNext()
        until { player.swaps.size >= 2 }
        assertEquals(listOf("t1"), player.swaps[1])
        assertEquals(1, queue.snapshot().currentIndex)
        assertEquals(0, player.count("skipToNext"))
        sources.queueLatencyMs = 10
        settled(5)
        assertEquals(1, queue.snapshot().currentIndex)
    }

    @Test
    fun previousWhileOnlyTheStartingSongIsLoadedGoesBackOrRestartsWhenWellIn() = run {
        sources.queueLatencyMs = 400
        queue.play(tracks(5), 2)
        queue.skipToPrevious()
        until { player.swaps.size >= 2 }
        assertEquals(listOf("t1"), player.swaps[1])

        queue.play(tracks(5), 3)
        player.playFor(5_000)
        val swaps = player.swaps.size
        queue.skipToPrevious()
        assertTrue("seekTo(0)" in player.calls)
        assertEquals(swaps, player.swaps.size, "well into the song, previous restarts it")
    }

    @Test
    fun pressingPlayAfterAPlayerErrorStartsTheSongAgain() = run {
        queue.play(tracks(3), 1)
        settled(3)
        player.fail(LightAudioError(LightAudioErrorKind.Source, "ERROR_CODE_IO_UNSPECIFIED", 1))
        val swaps = player.swaps.size
        queue.togglePlayPause()
        until { player.swaps.size > swaps }
        assertEquals("t1", player.swaps[swaps].first())
    }

    // ---- saving ----

    @Test
    fun theQueueIsOnlySaveableOnceThePlayerHoldsIt() = run {
        assertNull(queue.saveable())
        sources.queueLatencyMs = 60
        queue.play(tracks(4), 2)
        val early = assertNotNull(queue.saveable())
        assertEquals(2, early.currentIndex, "the queue's index, not the player's 0")
        settled(4)
        player.playFor(7_000)
        val saved = assertNotNull(queue.saveable())
        assertEquals(2, saved.currentIndex)
        assertEquals(7_000L, saved.positionMs)
    }

    @Test
    fun priorityFollowsTheSongThatIsPlaying() = run {
        queue.play(tracks(8), 1)
        settled(8)
        assertEquals(FetchGate.Priority.NOW_PLAYING, queue.priorityForSong("a:1"))
        assertEquals(FetchGate.Priority.UP_NEXT, queue.priorityForSong("a:2"))
        assertEquals(FetchGate.Priority.UP_NEXT, queue.priorityForSong("a:4"))
        assertEquals(FetchGate.Priority.QUEUE, queue.priorityForSong("a:5"))
        assertEquals(FetchGate.Priority.QUEUE, queue.priorityForSong("a:0"))
        assertNull(queue.priorityForSong("a:99"))
    }

    // ---- resetting (#64) ----

    /** A hand-over documented as 30 to 100 s could bring the queue back after "Clear all local data". */
    @Test
    fun aResetWhileTheQueueIsBeingHandedOverBringsNothingBack() = run {
        sources.queueLatencyMs = 80
        queue.play(tracks(5), 0)
        queue.reset()
        delay(300)
        assertEquals(1, player.swaps.size, "only the starting song ever reached the player")
        val s = queue.snapshot()
        assertTrue(s.queue.isEmpty())
        assertFalse(s.isPlaying)
        assertNull(queue.saveable())
    }

    @Test
    fun aResetClearsEveryFlag() = run {
        sources.streamStart = true
        queue.play(tracks(3), 0)
        assertFalse(queue.snapshot().canSeek)
        queue.setShuffle(true)
        queue.noteFailure("boom")
        queue.reset()
        // An empty queue has no song to be on: index 0, as the screens have always been given.
        assertEquals(PlaybackState().copy(currentIndex = 0), queue.snapshot())
        assertNull(queue.albumArtHint.value)
    }

    @Test
    fun aResetDuringALoadLeavesItNotLoading() = run {
        sources.startLatencyMs = 100
        queue.playAsync(tracks(3), 0)
        assertTrue(queue.snapshot().isLoading, "loading from the moment the play begins")
        queue.reset()
        delay(200)
        assertFalse(queue.snapshot().isLoading)
        assertEquals(0, player.count("setMediaQueue"))
    }

    // ---- the album-art hint belongs to its album (#77) ----

    private fun mixed() = listOf(track(0, albumId = "alb1"), track(1, albumId = "alb1"), track(2, albumId = "alb2"))

    @Test
    fun aHintAppliesToSongsOfItsAlbumAndNoOther() {
        val hint = AlbumArtHint("http://art/alb1", albumId = "alb1")
        assertEquals("http://art/alb1", hint.coverArtIdFor(track(0, albumId = "alb1")))
        assertNull(hint.coverArtIdFor(track(2, albumId = "alb2")))
        assertNull(hint.coverArtIdFor(null))
        assertNull(AlbumArtHint("http://art/x", albumId = null).coverArtIdFor(track(0, albumId = null)), "a hint for no album applies to nothing")
    }

    @Test
    fun theHintGivenToAPlayIsForTheAlbumOfTheSongItStarts() = run {
        queue.play(mixed(), 0, albumArtId = "http://art/alb1")
        assertEquals(AlbumArtHint("http://art/alb1", "alb1"), queue.albumArtHint.value)
    }

    @Test
    fun aReplayInTheSameAlbumKeepsTheHintAndOneInAnotherAlbumDropsIt() = run {
        queue.play(mixed(), 0, albumArtId = "http://art/alb1")
        settled(3)
        queue.jumpToAsync(1)
        delay(80)
        assertEquals("http://art/alb1", queue.albumArtHint.value?.coverArtId, "same album: the flash-free art is still right")
        queue.jumpToAsync(2)
        delay(80)
        assertNull(queue.albumArtHint.value, "another album: the hint would show the wrong art")
    }

    @Test
    fun aNewExplicitHintReplacesTheOldOne() = run {
        queue.play(mixed(), 0, albumArtId = "http://art/alb1")
        queue.play(mixed(), 2, albumArtId = "http://art/alb2")
        assertEquals(AlbumArtHint("http://art/alb2", "alb2"), queue.albumArtHint.value)
    }

    // ---- one projection (#63) ----

    /** The synchronous read and the live flow are the same function of the same inputs, so no situation can make them disagree. */
    @Test
    fun theSnapshotAndTheLiveStateAgreeInEverySituation() = run {
        suspend fun agree(situation: String) = assertEquals(queue.snapshot(), queue.state.first(), situation)

        agree("nothing")
        queue.restore(restored(4, index = 2))
        agree("restored, waiting for play")
        sources.startLatencyMs = 60
        queue.playAsync(tracks(4), 1)
        assertTrue(queue.snapshot().isLoading)
        agree("loading")
        settled(4)
        agree("playing")
        queue.togglePlayPause()
        delay(20)
        agree("paused")
        queue.togglePlayPause()
        sources.queueLatencyMs = 20
        queue.removeAt(3)
        until { player.held.size == 3 }
        agree("after an edit")
    }

    private companion object {
        /** Production timings scaled down so a hand-over takes tens of milliseconds, not seconds. */
        val FAST = PlayQueue.Timing(
            startPlaybackWaitMs = 200, streamStartWaitMs = 250, swapIndexWaitMs = 100, durationWaitMs = 300,
            handOverResumeWaitMs = 100, handOverSettleMs = 10, restoreWaitMs = 100,
            appendRetryDelaysMs = longArrayOf(60, 60, 60), addErrorShownMs = 300, serverRecheckWaitMs = 40,
        )
    }
}
