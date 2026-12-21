package com.musicplus.app.data.playback

import com.musicplus.app.PlaybackState
import com.musicplus.app.RepeatMode
import com.musicplus.app.Track
import com.musicplus.app.data.AppLogger
import com.musicplus.app.data.FetchGate
import com.musicplus.app.data.PlaybackStateRepository
import com.musicplus.app.data.ServerScope
import com.thelightphone.sdk.audio.LightAudioError
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioSource
import com.thelightphone.sdk.audio.LightMediaMetadata
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Why loading failed, for the line Now Playing shows. toString(), not the exception's class: the Light SDK's build check forbids reflection. */
internal fun loadFailureReason(e: Throwable): String = when {
    e.toString().contains("Timeout", ignoreCase = true) -> "server too slow"
    // The name did not resolve: the server's address did not resolve: no connection, or the server is offline.
    e is java.net.UnknownHostException || e is java.nio.channels.UnresolvedAddressException -> "server not found"
    e is java.net.ConnectException -> "can't connect"
    // A download cut off midway (the connection dropped) is an IOException with no message at all.
    e is java.io.IOException -> e.message?.takeIf { it.isNotBlank() } ?: "connection dropped"
    else -> e.message ?: e.toString()
}

/** What Now Playing says for a player error: plain words for the failures a person can do something about, the player's own text otherwise. */
internal fun playerErrorText(kind: String, diagnostic: String, fromServer: Boolean = true): String = when {
    "FILE_NOT_FOUND" in diagnostic -> "song file is missing"
    // The server and the VPN are only to blame for a song that is being read from the server. One read from a file on the phone that
    // fails is the file (or the swap onto it), and saying "VPN" for it sent the person off to check a connection that was fine.
    kind == "Source" && ("IO_" in diagnostic) && !fromServer -> "can't read song file"
    kind == "Source" && ("NETWORK_CONNECTION" in diagnostic || "TIMEOUT" in diagnostic) ->
        "connection lost, will resume"
    kind == "Source" && ("IO_" in diagnostic) -> "can't reach server"
    else -> "$kind: $diagnostic"
}

/**
 * The album art a caller already had in hand when it started a play (an album screen passes its own album's), kept with the album it
 * is for. Now Playing shows it on the first frame, where looking the art up by album id needs an async lookup and flashed the song's own
 * uncached art first (2026-09-18). It applies only to songs of that album: it used to be kept for the whole queue, so a song from
 * another album showed the first album's art (#77).
 */
data class AlbumArtHint(val coverArtId: String, val albumId: String?) {
    /** The hint's cover-art id if [track] is a song of its album, else null: the caller falls through to looking the album up. */
    fun coverArtIdFor(track: Track?): String? = coverArtId.takeIf { albumId != null && albumId == track?.albumId }
}

/** What the player has been given for the current queue. It decides which index the screen shows and whether the queue can be edited without touching the player. */
enum class Hold {
    /** Nothing: a queue restored from disk and not started, one that was cleared, or a play that has not reached the player yet. The queue is all there is to edit. */
    NOTHING,

    /**
     * Part of it: the player holds only the song that is starting (a play loads that one first so audio begins at once; the rest is
     * handed over 30 to 100 s later when it has to be downloaded), or is being handed a new list. Its own index is relative to the
     * list it holds, not to the queue, so the queue's index is the one the app is heading for (issue #47: reading the player's index
     * here showed queue position 0 as playing, with the wrong title, the marker on row 0 and the wrong song scrobbled).
     */
    PARTIAL,

    /** The whole queue: the player's own index is the queue index. */
    WHOLE,
}

/**
 * Everything the app itself decides about what is playing, in ONE value, so a transition is one assignment. It used to be seven
 * separate flows written one after another, and a collector (which runs at every assignment on the main-immediate scope) saw the
 * new queue with the old flags: a song scrobbled before it started (#74), and a restored queue that read as "loading" (#63).
 */
internal data class Session(
    val queue: List<Track> = emptyList(),
    /** The index the app is heading for; what the screen shows while [hold] is not [Hold.WHOLE]. */
    val pendingIndex: Int = 0,
    val hold: Hold = Hold.NOTHING,
    /** True only for the real network-bound window of a play, distinct from "restored and waiting for the person to press play". */
    val loading: Boolean = false,
    /**
     * What the play/pause icon shows while the player is being re-prepared under it. `setMediaQueue` makes the real `isPlaying` drop
     * out and come back, twice, over about 0.8 s, and the icon followed it, PAUSE, PLAY, PAUSE, PLAY, PAUSE, on every song start
     * (reported on the phone, 2026-09-19). null shows the real state.
     */
    val holdingPlaying: Boolean? = null,
    /** The songs the player holds as a stream it cannot seek in, see [SongSource.seekable]. */
    val streaming: Set<String> = emptySet(),
    val shuffle: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val endlessPlay: Boolean = false,
    /**
     * How many songs at the front of [queue] the player does not hold yet while the rest is being filled in around the song that
     * started the play (see [fillInIncrementally]): the player's index plus this is the queue's while [Hold.PARTIAL] is followed along.
     * Zero whenever the player holds the queue whole.
     */
    val headGap: Int = 0,
    /** Why the last attempt to get a song, or the rest of the queue, ready failed: the player never got anything to fail on. */
    val loadError: String? = null,
)

/** The player's own live values, read together. */
internal data class PlayerReading(val index: Int, val isPlaying: Boolean, val positionMs: Long, val durationMs: Long, val error: LightAudioError?)

private data class Resolved(val index: Int, val isPending: Boolean)

/**
 * Whether the player's own index can be trusted for the current queue, or the index the app is heading for must stand in. A queue
 * the player has not been given (restored from disk) must not read the player's stale default index 0 as a queue index: it can be
 * in range by luck, and used to show whatever the player happened to hold.
 */
private fun resolve(s: Session, playerIndex: Int): Resolved {
    val pending = s.pendingIndex.coerceIn(0, (s.queue.size - 1).coerceAtLeast(0))
    return when {
        s.hold == Hold.PARTIAL -> Resolved(pending, isPending = false)
        s.hold == Hold.WHOLE && playerIndex in s.queue.indices -> Resolved(playerIndex, isPending = false)
        else -> Resolved(pending, isPending = true)
    }
}

/**
 * The one projection of [Session] and the player's live values into the [PlaybackState] every screen shows. The live flow and the
 * synchronous snapshot both call it, so they cannot disagree: they used to be two hand-written copies, and drifted (the snapshot
 * read a restored queue as loading, #63; an earlier drift showed stale art and title on every navigation, 2026-09-18).
 *
 * While the index is only pending, the player's own position, duration and playing flag still describe the previous song, so they are
 * zeroed rather than paired with the new song's title (confirmed on the phone, 2026-09-18: the playhead of the old song moved under the
 * new one's title).
 */
internal fun project(s: Session, p: PlayerReading): PlaybackState {
    val resolved = resolve(s, p.index)
    val track = s.queue.getOrNull(resolved.index)
    val shownPlaying = !resolved.isPending && (s.holdingPlaying ?: p.isPlaying)
    return PlaybackState(
        canSeek = track?.id !in s.streaming,
        queue = s.queue,
        currentIndex = resolved.index,
        isPlaying = shownPlaying,
        positionMs = if (resolved.isPending) 0L else p.positionMs,
        // A stream has no length until the server declares one or it has been read to the end, and the player reports 0 until then,
        // which showed as "0:51 / 0:00".
        durationMs = (if (resolved.isPending) 0L else p.durationMs).takeIf { it > 0L } ?: ((track?.durationSec ?: 0) * 1000L),
        shuffle = s.shuffle,
        repeatMode = s.repeatMode,
        endlessPlay = s.endlessPlay,
        // A real playback failure (bad stream URL, auth, unsupported format) used to look the same as "still loading".
        errorMessage = p.error?.let { playerErrorText(it.kind.toString(), it.diagnostic, fromServer = track?.id in s.streaming) } ?: s.loadError,
        isLoading = s.loading && !shownPlaying,
    )
}

/**
 * The queue and the player under one owner: "this queue, this position" goes in, and how the player gets there, and the one state
 * that is reported, are decided here. Screens and the other playback behaviours (listens, track end, sleep timer, error recovery,
 * persistence) never touch the player.
 *
 * **The queue is the desired state and the player converges to it.** Every edit changes the queue at once, so a screen shows it
 * immediately, and asks for one hand-over ([handOver]): resolve every song, then swap the player onto the queue keeping the song
 * that is playing where it is. There is exactly one such routine, where there were two hand-written copies (the queue extension
 * after a play, and the rebuild after an edit) plus a third sequence in the play/pause toggle, and it reads the queue as it is when
 * it runs, so a run of edits collapses into the last one.
 *
 * **Supersession is decided here and only here.** [epoch] changes when the content is replaced (a new play, a reset): whatever was
 * in flight for the old content must not touch the queue, the player or the flags afterwards. A newer hand-over request cancels the
 * one still resolving. The swap itself, from `setMediaQueue` to the player settling, is not interrupted once it has begun (the
 * player bounces for about a second, and a second hand-over reading the position in the middle would resume from 0:00), and the next
 * one waits its turn.
 *
 * Everything runs on [scope], which must be the main thread: the SDK player's methods throw off the thread that created its
 * controller (confirmed on the phone, 2026-09-17).
 */
class PlayQueue(
    private val player: QueuePlayer,
    private val sources: SongSources,
    private val scope: CoroutineScope,
    private val isPlayable: (Track) -> Boolean,
    /** A short line for the person: "Skipped ...". */
    private val notify: (String) -> Unit,
    /** A new play began: the same song heard again is a new listen. */
    private val onNewPlay: () -> Unit,
    /** The queue or the position settled: worth saving now rather than at the next periodic save. */
    private val checkpoint: () -> Unit,
    /** Asks the server of a song that looks unreachable whether it is, right now (a ping, which records the answer); [isPlayable] is read again after. */
    private val recheckServer: suspend (serverId: String) -> Unit = {},
    private val timing: Timing = Timing(),
) {
    class Timing(
        /** The longest the loading icon stays up waiting for audio to start. */
        val startPlaybackWaitMs: Long = 3_000L,
        /** How long the queue's fetches are held back for a streaming song to start: fetching them at once starved it for 95 s on a weak cellular link (2026-09-23). */
        val streamStartWaitMs: Long = 60_000L,
        /** How long to wait for the player's own index to reach the target after a swap. */
        val swapIndexWaitMs: Long = 2_000L,
        /** Caps the wait for the new list's duration before seeking (a seek before it is known clamps to 0, see [QueuePlayer]). */
        val durationWaitMs: Long = 5_000L,
        val handOverResumeWaitMs: Long = 1_500L,
        /** How long the loading icon stays up after a stream is swapped onto its file: the swap was silent for 1 to 2.2 s on the phone, longer for a long song. */
        val swapResumeWaitMs: Long = 6_000L,
        /** The player bounced for about 0.8 s after a hand-over on the phone; this covers it. */
        val handOverSettleMs: Long = 800L,
        /** The longest anything waits for the saved queue to be restored. */
        val restoreWaitMs: Long = 3_000L,
        /** The longest to wait, with the songs before the playing one ready, for the playing song to be clear of its end before inserting them. */
        val insertBeforeWaitMs: Long = 4_000L,
        /** Waits before the 1st, 2nd and 3rd go at a song that could not be added to the queue; a 4th failure gives the song up. */
        val appendRetryDelaysMs: LongArray = longArrayOf(10_000, 30_000, 90_000),
        /** How long a "couldn't add to the queue" line stays on Now Playing. */
        val addErrorShownMs: Long = 15_000L,
        /** How long to wait, with songs to add, for their server to be marked reachable again after the connection is back. */
        val serverRecheckWaitMs: Long = 5_000L,
    )

    private val session = MutableStateFlow(Session())
    private val art = MutableStateFlow<AlbumArtHint?>(null)

    /** The album-art hint of the current play, if any, set with the queue; see [AlbumArtHint]. */
    val albumArtHint: StateFlow<AlbumArtHint?> = art.asStateFlow()

    /** The queue, for whoever keeps it saved. */
    val queue: Flow<List<Track>> = session.map { it.queue }.distinctUntilChanged()

    val playerError: StateFlow<LightAudioError?> get() = player.error
    val isPlaying: StateFlow<Boolean> get() = player.isPlaying

    /**
     * The live state: ONE flat `combine` over every input. A nested one (the player's five flows combined first, then with the
     * session) put the player's values two hops from the collector and the session's one, so a session change could be seen paired
     * with the player's previous index for a tick: the new queue with the old song's index. Flat, every input is one hop and they
     * arrive in the order they were assigned. (Six inputs is past the typed overloads, hence the array form.)
     */
    val state: Flow<PlaybackState> = combine(
        listOf<Flow<Any?>>(session, player.currentMediaItemIndex, player.isPlaying, player.positionMs, player.durationMs, player.error),
    ) { v ->
        @Suppress("UNCHECKED_CAST")
        project(v[0] as Session, PlayerReading(v[1] as Int, v[2] as Boolean, v[3] as Long, v[4] as Long, v[5] as LightAudioError?))
    }

    /**
     * The same state, read synchronously: every input is `StateFlow`-backed (confirmed in the SDK's player), so this is a real
     * value, not a guess. Seeds a fresh screen's `stateIn` so Now Playing does not flash to empty on every navigation.
     */
    fun snapshot(): PlaybackState = project(session.value, readPlayer())

    private fun readPlayer() = PlayerReading(
        player.currentMediaItemIndex.value, player.isPlaying.value, player.positionMs.value, player.durationMs.value, player.error.value,
    )

    // ---- what is in flight ----

    /** Changes when the content is replaced (a new play, a reset); see the class doc. */
    private var epoch = 0
    private var startJob: Job? = null
    private var syncJob: Job? = null
    /** The last of the appends being resolved for an in-place add (see [appendInPlace]); each waits for the one before it. */
    private var appendJob: Job? = null
    /** Counts in-place edits (and the full hand-overs that replace them), so only the latest one flips the hold back to [Hold.WHOLE]. */
    private var editSeq = 0
    /** True from an in-place edit until the player's own index has caught up with it: the player already holds the queue then, though the hold reads [Hold.PARTIAL]. */
    private var inPlaceSettling = false
    private val handOverLock = Mutex()

    /** Set at the very top of [play]; once a real play has started this process, restoring old state over it is never correct again. */
    var hasStartedRealPlay = false
        private set

    private val restoreDone = CompletableDeferred<Unit>()

    /** The saved position, applied the first time a restored queue is played (a restore only reads, it never loads the player). */
    private var restoredPositionMs = 0L

    /** The whole queue's order captured the moment shuffle turns on, so turning it off restores it exactly. Null: not shuffled. */
    private var preShuffleOrder: List<String>? = null

    private fun supersede() {
        epoch++
        startJob?.cancel()
        syncJob?.cancel()
        appendJob?.cancel()
        appendRetryJob?.cancel()
        appendRetries.clear()
        appendAttempts.clear()
        failedSync = null
        editSeq++
        inPlaceSettling = false
    }

    // ---- reading the queue ----

    /**
     * The queue index the player is really on. Everything that edits or reads the queue relative to "what is playing" (remove, move,
     * shuffle, the repeat wrap, saving) must use this rather than the player's own index, which is relative to whatever list the
     * player holds.
     */
    private fun queueIndex(): Int = resolve(session.value, player.currentMediaItemIndex.value).index

    private fun shownPlaying(): Boolean = session.value.holdingPlaying ?: player.isPlaying.value

    /**
     * How urgently [songId] is wanted right now: the playing song, one of the next few, elsewhere in the queue, or null when it is
     * not in the queue at all. Read by [FetchGate] as it schedules, so a download of the song that is playing (or about to) is
     * served ahead of the rest of the backlog.
     */
    fun priorityForSong(songId: String): FetchGate.Priority? {
        val queued = session.value.queue
        val index = queued.indexOfFirst { it.id == songId }
        if (index < 0) return null
        val current = queueIndex()
        return when {
            index == current -> FetchGate.Priority.NOW_PLAYING
            index > current && index <= current + TrackSources.UP_NEXT_COUNT -> FetchGate.Priority.UP_NEXT
            else -> FetchGate.Priority.QUEUE
        }
    }

    // ---- playing ----

    /**
     * Starts [tracks] at [requestedIndex] (the first song from there that can be played). Suspends until the first song is playing
     * or has failed; the rest of the queue is handed over in the background.
     *
     * Issue #7: `setMediaQueue` takes every item's source resolved up front (there is no lazy per-item resolution in the player), so
     * resolving the whole queue first meant a multi-track "play album" tap blocked audibly starting on downloading the entire album.
     * The starting song is loaded alone, and [handOver] fills in around it once audio is flowing.
     */
    suspend fun play(tracks: List<Track>, requestedIndex: Int, albumArtId: String? = null) {
        launchPlay(tracks, requestedIndex, albumArtId)?.join()
    }

    /**
     * [play], launched on this queue's own scope. A screen's own scope is tied to its composition, and navigating away disposes it:
     * a coroutine launched there was cancelled before `play()` ever ran, and every tap stuck at 0:00 with no log output (root cause of
     * the playback-stall bug, 2026-09-17). The synchronous part, which sets the queue and the index every screen resolves its
     * current song from, has already run when this returns, so a caller can navigate to Now Playing at once instead of after the
     * whole (potentially multi-second) load.
     */
    fun playAsync(tracks: List<Track>, requestedIndex: Int, albumArtId: String? = null) {
        launchPlay(tracks, requestedIndex, albumArtId)
    }

    private var recheckBeforePlay: Job? = null

    private fun launchPlay(tracks: List<Track>, requestedIndex: Int, albumArtId: String?): Job? {
        if (tracks.isEmpty()) return null
        recheckBeforePlay?.cancel()
        val wanted = tracks[requestedIndex.coerceIn(0, tracks.lastIndex)]
        val serverId = ServerScope.serverOf(wanted.id)
        if (serverId == null || isPlayable(wanted)) return beginPlay(tracks, requestedIndex, albumArtId)
        // The song looks unreachable (its server was marked down, perhaps a while ago: nothing is asking it, so nothing would mark it up
        // again soon, see ServerReachability). Ask now, briefly, before skipping past it: the VPN may be back.
        return scope.launch {
            withTimeoutOrNull(RECHECK_BEFORE_PLAY_MS) { recheckServer(serverId) }
            beginPlay(tracks, requestedIndex, albumArtId)?.join()
        }.also { recheckBeforePlay = it }
    }

    private fun beginPlay(tracks: List<Track>, requestedIndex: Int, albumArtId: String?): Job? {
        val requested = requestedIndex.coerceIn(0, tracks.lastIndex)
        // A song that cannot be played (its server is off or unreachable, nothing on the phone) is not started: the first one after
        // it that can be is.
        val startIndex = tracks.indices.firstOrNull { it >= requested && isPlayable(tracks[it]) } ?: requested
        if (startIndex != requested) notify("Skipped \"${tracks[requested].title}\": server not reachable")

        hasStartedRealPlay = true
        onNewPlay()
        supersede()
        loneItem = null // until this play's own starting song is given to the player
        // One assignment: the new queue, with nothing yet given to the player for it, and loading from this moment (so the icon shows
        // it even while the player is not ready).
        session.update { it.copy(queue = tracks, pendingIndex = startIndex, hold = Hold.NOTHING, holdingPlaying = null, loading = true, loadError = null) }
        // A hint the caller gives is for the album of the song it starts; one already held is kept for a replay in the same album (a tap
        // on a queue row, a retry) and dropped for a song of another.
        val startAlbumId = tracks[startIndex].albumId
        art.value = albumArtId?.let { AlbumArtHint(it, startAlbumId) } ?: art.value?.takeIf { it.albumId != null && it.albumId == startAlbumId }
        // Pause whatever was playing the instant the screen switches to the new song: loading can take a real, visible amount of
        // time, and leaving the old song running meant it kept audibly playing under the new song's title (reported live).
        player.pause()
        val startEpoch = epoch
        return scope.launch { startPlayback(startEpoch, tracks, startIndex) }.also { startJob = it }
    }

    /**
     * What the player holds when it holds only the song [startPlayback] gave it: that song and the source it was given. While set,
     * [handOver] can fill the queue in around the playing song instead of replacing the player's list (which pauses it for about half
     * a second and has to put it back where it was). Cleared by anything that gives the player a list of its own.
     */
    private var loneItem: Pair<String, SongSource>? = null

    private suspend fun startPlayback(startEpoch: Int, tracks: List<Track>, startIndex: Int) {
        val startTrack = tracks[startIndex]
        var streaming = false
        try {
            if (!player.awaitReady()) return
            if (startEpoch != epoch) return
            AppLogger.d(TAG, "play(): resolving starting song (index=$startIndex of ${tracks.size})")
            val source = try {
                sources.resolveStart(startTrack)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The file could not be fetched (server slow or unreachable). Say so rather than leave a song that looks like it
                // is loading forever; pressing play tries again, the player holds nothing.
                AppLogger.e(TAG, "play(): could not load \"${startTrack.title}\"", e)
                updateIf(startEpoch) { it.copy(loadError = "$LOAD_ERROR${loadFailureReason(e)}") }
                return
            }
            if (startEpoch != epoch) return // a newer play began while this resolved; it owns the player
            streaming = source is SongSource.Streamed
            // A play that started from a small stand-in leaves the real file on the phone for the next one.
            if ((source as? SongSource.OnPhone)?.lowQuality == true) scope.launch { sources.fetchFullQuality(startTrack) }
            player.setMediaQueue(listOf(startTrack.toItem(source)), 0)
            loneItem = startTrack.id to source
            session.update {
                it.copy(
                    streaming = streamingOf(listOf(startTrack), listOf(source)),
                    // Only the starting song is in the player, unless it is the whole queue; the hand-over flips this.
                    hold = if (tracks.size <= 1) Hold.WHOLE else Hold.PARTIAL,
                )
            }
            player.play()
            // Keep the loading state until audio actually starts (or it fails, or 3 s pass): the player takes about half a second
            // between play() and reporting isPlaying, and the icon used to show PLAY for that gap before flipping to PAUSE.
            withTimeoutOrNull(timing.startPlaybackWaitMs) {
                combine(player.isPlaying, player.error) { playing, error -> playing || error != null }.first { it }
            }
        } finally {
            updateIf(startEpoch) { it.copy(loading = false) }
        }
        // Persist the new position right away rather than at the next periodic save: a kill right after starting a song then
        // resumes from roughly the right place instead of wherever the previous song was.
        checkpoint()
        // A song that starts as a stream plays to its end as one: swapping it onto its file is a second or two of silence (there is no
        // seamless swap of a stream without an SDK change), and waiting for a small file first starts later than the stream does. The
        // cost is that this one song cannot seek; the queue after it still fills in around it.
        if (tracks.size > 1) {
            requestSync(
                waitForAudio = streaming,
                swapOntoFile = null,
                fillQueue = tracks.size > 1,
                onFailure = { e ->
                    // The current song is already playing; only the rest of the queue could not be fetched. Keep playing it, and say
                    // what happened: "next" still works.
                    if (tracks.size > 1) updateIf(startEpoch) { it.copy(loadError = "$LOAD_ERROR${loadFailureReason(e)}") }
                },
            )
        }
    }

    // ---- handing the queue to the player ----

    /**
     * Asks for the player to be brought up to the queue as it is now. Cancels a hand-over still resolving: the one asked for last
     * reads the latest queue, so a run of edits ends as one.
     */
    private fun requestSync(waitForAudio: Boolean = false, swapOntoFile: Track? = null, fillQueue: Boolean = true, onFailure: (Throwable) -> Unit) {
        val forEpoch = epoch
        syncJob?.cancel()
        failedSync = null
        // A full hand-over reads the latest queue, appends still being resolved included, so they need not finish on their own.
        appendJob?.cancel()
        editSeq++
        inPlaceSettling = false
        syncJob = scope.launch {
            try {
                // A song that is streaming has the connection to itself until audio is flowing.
                if (waitForAudio) awaitAudioStarted()
                swapOntoFile?.let { swapPlayingStreamOntoItsFile(forEpoch, it) }
                if (fillQueue) handOver(forEpoch)
                if (forEpoch == epoch) session.update { if (it.loadError?.startsWith(LOAD_ERROR) == true) it.copy(loadError = null) else it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "could not bring the player up to the queue", e)
                if (forEpoch == epoch) {
                    onFailure(e)
                    // Nothing else would try again: the player holds only the song that is playing. Do it when the connection is back.
                    if (fillQueue) failedSync = { requestSync(waitForAudio = false, swapOntoFile = null, fillQueue = true, onFailure = onFailure) }
                }
            }
        }
    }

    /**
     * Resolves every song of the queue (whatever is not on the phone yet is fetched, concurrently, in the order [FetchGate] serves
     * them and only as many at a time as the connection can take; see [TrackSources.resolveQueue]), then swaps the player onto it,
     * putting the song that is playing back where it was.
     *
     * The position is read after the resolve, not before: the song keeps playing while its neighbours download, and a position read
     * before was replayed from the top of that stretch (a queue edit on a slow link jumped back tens of seconds). The swap carries the
     * player's known cost for any `setMediaQueue` mid-playback: a brief (about 0.25 to 0.5 s) audible pause, traded for not blocking on
     * the whole queue's download before any audio starts. `seekTo` clamps to the duration, and `setMediaQueue` resets that to 0, so the
     * seek waits for the new duration or it lands at 0:00 (Forgejo #12); a source whose duration never resolves cannot hang a hand-over
     * because that wait is capped.
     */
    private suspend fun handOver(forEpoch: Int) {
        val wanted = session.value
        if (fillInIncrementally(forEpoch, wanted)) {
            if (forEpoch == epoch) checkpoint()
            return
        }
        // A song that cannot be got must not cost the others: they are handed over, it comes off the queue and is tried again (as for an
        // add). Before this one stalled download left the player holding only the song that was playing, with the rest listed on screen
        // and never played, and nothing retried (2026-12-21).
        val got = arrayOfNulls<SongSource>(wanted.queue.size)
        val failed = mutableListOf<Pair<Int, Throwable>>()
        sources.resolveQueueEach(wanted.queue, wanted.pendingIndex, { forEpoch == epoch }, onFailed = { i, e -> failed += i to e }) { i, source -> got[i] = source }
        if (forEpoch != epoch) return
        // The song being played has nothing to fall back on: its failure is the hand-over's.
        failed.firstOrNull { it.first == wanted.pendingIndex }?.let { throw it.second }
        val kept = wanted.queue.indices.filter { got[it] != null }
        val queue = kept.map { wanted.queue[it] }
        val resolved = kept.map { got[it]!! }
        val target = kept.indexOf(wanted.pendingIndex)
        if (failed.isNotEmpty()) {
            failed.forEach { (i, e) -> AppLogger.d(TAG, "could not get \"${wanted.queue[i].title}\" for the queue yet: ${loadFailureReason(e)}") }
            updateIf(forEpoch) { it.copy(queue = queue, pendingIndex = target) }
        }
        handOverLock.withLock {
            withContext(NonCancellable) {
                if (forEpoch != epoch) return@withContext
                if (fillInAroundPlayingSong(forEpoch, queue, resolved, target)) return@withContext
                val savedPositionMs = player.positionMs.value
                val wasPlaying = shownPlaying()
                // The player's own index is meaningless until the swap lands; the queue's is what the screen shows meanwhile.
                updateIf(forEpoch) { it.copy(hold = Hold.PARTIAL, pendingIndex = target, holdingPlaying = wasPlaying) }
                try {
                    loneItem = null
                    player.setMediaQueue(queue.toItems(resolved), target)
                    updateIf(forEpoch) { it.copy(streaming = streamingOf(queue, resolved)) }
                    // Flip only once the player's own index has caught up, so the switch changes nothing on screen (issue #47).
                    withTimeoutOrNull(timing.swapIndexWaitMs) { player.currentMediaItemIndex.first { it == target } }
                    updateIf(forEpoch) { it.copy(hold = Hold.WHOLE) }
                    withTimeoutOrNull(timing.durationWaitMs) { player.durationMs.first { it > 0L } }
                    if (forEpoch == epoch) {
                        player.seekTo(savedPositionMs)
                        // The person's own pause (which clears the hold, see togglePlayPause) wins over resuming.
                        val resume = wasPlaying && session.value.holdingPlaying == true
                        if (resume) player.play()
                        // Waits out the player's own re-preparing so the real state is only shown again once it has stopped bouncing.
                        if (resume) withTimeoutOrNull(timing.handOverResumeWaitMs) { player.isPlaying.first { it } }
                        delay(timing.handOverSettleMs)
                    }
                } finally {
                    session.update { it.copy(holdingPlaying = null) }
                }
            }
        }
        if (forEpoch == epoch && failed.isNotEmpty()) retryAppendLater(failed.map { wanted.queue[it.first] }, failed.first().second)
        if (forEpoch == epoch) checkpoint()
    }

    /**
     * The hand-over for the common case, a play that has just started: the player holds only the song that is playing, so the rest of
     * the queue goes in around it, a song at a time as each is ready, instead of all at once when the slowest has arrived. The songs
     * after the playing one come first and go in as they arrive, so "up next" is there after one download, not after the whole queue's;
     * the player never pauses (adding after the playing item does not touch it, and a song that ends before the next one lands simply
     * carries on when it does). The songs before it go in together at the end, when none is still being fetched. Until then the player's
     * index is short of the queue's by [Session.headGap].
     *
     * A song that cannot be got comes off the queue and is tried again later ([retryAppendLater]). Returns false, having changed
     * nothing, when this is not that case (the player holds something else, or its song is not the one the queue is on).
     */
    private suspend fun fillInIncrementally(forEpoch: Int, wanted: Session): Boolean {
        val lone = loneItem ?: return false
        val target = wanted.pendingIndex
        val queue = wanted.queue
        if (queue.size < 2 || target !in queue.indices || lone.first != queue[target].id) return false
        if (player.currentMediaItemIndex.value != 0 || wanted.hold != Hold.PARTIAL) return false
        loneItem = null
        updateIf(forEpoch) { it.copy(headGap = target, streaming = streamingOf(listOf(queue[target]), listOf(lone.second))) }
        // The hold stays PARTIAL, so skips and jumps made meanwhile still rebuild the player instead of trusting an index into songs it
        // does not hold yet. The song shown follows the player as it moves through the songs already inserted after the first.
        val follow = scope.launch {
            player.currentMediaItemIndex.collect { index ->
                updateIf(forEpoch) { now ->
                    if (now.hold == Hold.PARTIAL && now.headGap > 0) now.copy(pendingIndex = (index + now.headGap).coerceIn(0, (now.queue.size - 1).coerceAtLeast(0))) else now
                }
            }
        }
        try {
            return fillInAfterAndBefore(forEpoch, queue, target, lone.second, follow)
        } finally {
            follow.cancel()
        }
    }

    private suspend fun fillInAfterAndBefore(forEpoch: Int, queue: List<Track>, target: Int, loneSource: SongSource, follow: Job): Boolean {

        val failed = mutableListOf<Track>()
        var failure: Throwable? = null
        var after = 0
        var removedAfter = 0
        val tail = queue.subList(target + 1, queue.size)
        if (tail.isNotEmpty()) {
            sources.resolveQueueEach(tail, -1, { forEpoch == epoch }, onFailed = { i, e ->
                handOverLock.withLock {
                    // Songs not handed over yet sit at the end of the queue, so the failed one is the next after those that went in.
                    updateIf(forEpoch) { now -> now.copy(queue = now.queue.toMutableList().also { it.removeAt(target + 1 + after) }) }
                }
                removedAfter++
                failed += tail[i]
                failure = e
                AppLogger.d(TAG, "could not get \"${tail[i].title}\" for the queue yet: ${loadFailureReason(e)}")
            }) { i, source ->
                handOverLock.withLock {
                    withContext(NonCancellable) {
                        if (forEpoch != epoch) return@withContext
                        player.addMediaItems(1 + after, listOf(tail[i].toItem(source)))
                        after++
                        updateIf(forEpoch) { it.copy(streaming = it.streaming + streamingOf(listOf(tail[i]), listOf(source))) }
                    }
                }
            }
        }
        if (forEpoch != epoch) return true

        // The songs before the playing one: resolved in the background as well, then inserted together.
        val head = queue.subList(0, target)
        val got = arrayOfNulls<SongSource>(head.size)
        if (head.isNotEmpty()) {
            sources.resolveQueueEach(head, head.size, { forEpoch == epoch }, onFailed = { i, e ->
                failed += head[i]
                failure = e
                AppLogger.d(TAG, "could not get \"${head[i].title}\" for the queue yet: ${loadFailureReason(e)}")
            }) { i, source -> got[i] = source }
            if (forEpoch != epoch) return true
            // Inserting ahead of the playing song moves the player's index, and a song that finishes during it would carry on to the
            // wrong item: not while one is about to end. By then the player may be on a later song, which is fine, it is only a shift.
            // (Followed along until here; from now the insert itself moves the index, which the lines below account for.)
            withTimeoutOrNull(timing.insertBeforeWaitMs) {
                while (true) {
                    val duration = player.durationMs.value
                    if (duration <= 0L || duration - player.positionMs.value >= IN_PLACE_MIN_REMAINING_MS) break
                    delay(100)
                }
            }
        }
        follow.cancel()
        handOverLock.withLock {
            withContext(NonCancellable) {
                if (forEpoch != epoch) return@withContext
                val keptIndices = head.indices.filter { got[it] != null }
                val dropped = head.size - keptIndices.size
                // Failed songs before the playing one leave the queue first, in one step with the gap that shrinks by as many.
                if (dropped > 0) {
                    updateIf(forEpoch) { now ->
                        now.copy(queue = now.queue.filterIndexed { qi, _ -> qi >= head.size || got[qi] != null }, headGap = now.headGap - dropped)
                    }
                }
                if (keptIndices.isNotEmpty()) {
                    val items = keptIndices.map { head[it].toItem(got[it]!!) }
                    val shiftedTo = player.currentMediaItemIndex.value + items.size
                    updateIf(forEpoch) { it.copy(hold = Hold.PARTIAL, pendingIndex = (it.headGap + player.currentMediaItemIndex.value)) }
                    player.addMediaItems(0, items)
                    withTimeoutOrNull(timing.swapIndexWaitMs) { player.currentMediaItemIndex.first { it == shiftedTo } }
                    updateIf(forEpoch) { it.copy(streaming = it.streaming + streamingOf(keptIndices.map { i -> head[i] }, keptIndices.map { i -> got[i]!! })) }
                }
                updateIf(forEpoch) { it.copy(hold = Hold.WHOLE, headGap = 0) }
            }
        }
        if (forEpoch == epoch && failed.isNotEmpty()) retryAppendLater(failed, failure ?: IOException("the connection dropped"))
        return true
    }

    /**
     * Puts the song that is playing, as a stream, onto its own file the moment that file is on the phone: a transcode has no length so
     * it cannot seek, and this is what makes it seekable. One player call carries the position (`setMediaQueue`'s start position,
     * SDK 0.4.x), so the song carries on from where it was after the player's own re-prepare of a local file, a fraction of what
     * the swap inside [handOver] costs: that one waits for every other song of the queue to download first, then pauses, re-seeks
     * and resumes in separate steps (about 2 s of silence on the phone). Done here, early and alone, the queue is then filled in
     * around the file by [fillInAroundPlayingSong] and nothing else touches what is playing.
     */
    private suspend fun swapPlayingStreamOntoItsFile(forEpoch: Int, track: Track) {
        val lone = loneItem ?: return
        if (lone.first != track.id || lone.second !is SongSource.Streamed) return
        val file = sources.resolveQueue(listOf(track), 0) { forEpoch == epoch }?.singleOrNull() ?: return
        if (file !is SongSource.OnPhone) return
        handOverLock.withLock {
            withContext(NonCancellable) {
                if (forEpoch != epoch || loneItem?.first != track.id) return@withContext
                val duration = player.durationMs.value
                val positionMs = player.positionMs.value
                if (duration > 0L && duration - positionMs < IN_PLACE_MIN_REMAINING_MS) return@withContext // the swap in handOver will do
                val wasPlaying = shownPlaying()
                // The swap is about a second of silence. Showing "playing" through it, as the hand-over does to keep the icon from
                // bouncing, reads as a fault; the loading icon says what is happening, once, and PAUSE comes back with the audio.
                if (wasPlaying) updateIf(forEpoch) { it.copy(holdingPlaying = false, loading = true) }
                try {
                    val swappedAt = System.nanoTime()
                    player.setMediaQueue(listOf(track.toItem(file)), 0, positionMs)
                    loneItem = track.id to file
                    updateIf(forEpoch) { it.copy(streaming = streamingOf(listOf(track), listOf(file))) }
                    if (wasPlaying) {
                        val resumed = withTimeoutOrNull(timing.swapResumeWaitMs) { player.isPlaying.first { it } } != null
                        AppLogger.d(TAG, "swapped \"${track.title}\" onto its file at ${positionMs} ms; audio ${if (resumed) "back" else "NOT back"} after ${(System.nanoTime() - swappedAt) / 1_000_000} ms")
                        // Back: show playing while the player settles (it bounced for about 0.8 s after a swap on the phone).
                        updateIf(forEpoch) { it.copy(holdingPlaying = if (resumed) true else null, loading = false) }
                    }
                    delay(timing.handOverSettleMs)
                } finally {
                    session.update { it.copy(holdingPlaying = null) }
                    updateIf(forEpoch) { it.copy(loading = false) }
                }
            }
        }
    }

    /**
     * The hand-over without a swap: when the player still holds only the starting song, and the queue's own source for that song is
     * the one it was given, the songs before it and after it are inserted around it. It keeps playing the whole time (no pause, no
     * position to put back, nothing to hold on screen), which is what [handOver]'s swap cannot do. Returns false, having changed
     * nothing, when the swap is needed: the player holds something else, the song is about to end (a finished item would move on to
     * the first inserted one), or its source changed (a stream that is now on the phone is swapped onto the file, which is what makes
     * it seekable).
     */
    private suspend fun fillInAroundPlayingSong(forEpoch: Int, queue: List<Track>, resolved: List<SongSource>, target: Int): Boolean {
        val lone = loneItem ?: return false
        if (queue.size < 2 || target !in queue.indices || lone != (queue[target].id to resolved[target])) return false
        if (player.currentMediaItemIndex.value != 0) return false
        val duration = player.durationMs.value
        if (duration <= 0L || duration - player.positionMs.value < IN_PLACE_MIN_REMAINING_MS) return false
        val items = queue.toItems(resolved)
        loneItem = null
        // After the playing song first, so the indices of the ones before it are still what they were when they go in.
        if (target < items.lastIndex) player.addMediaItems(1, items.subList(target + 1, items.size))
        if (target > 0) player.addMediaItems(0, items.subList(0, target))
        updateIf(forEpoch) { it.copy(hold = Hold.PARTIAL, pendingIndex = target) }
        // Flip only once the player's own index has caught up, so the switch changes nothing on screen (issue #47).
        withTimeoutOrNull(timing.swapIndexWaitMs) { player.currentMediaItemIndex.first { it == target } }
        updateIf(forEpoch) { it.copy(hold = Hold.WHOLE, streaming = streamingOf(queue, resolved)) }
        return true
    }

    /** Suspends until the player reports audio playing or an error, or [Timing.streamStartWaitMs] passes. */
    private suspend fun awaitAudioStarted() {
        withTimeoutOrNull(timing.streamStartWaitMs) {
            combine(player.isPlaying, player.error) { playing, error -> playing || error != null }.first { it }
        }
    }

    /** Applies [change] unless the content it was made for has been replaced since. */
    private inline fun updateIf(forEpoch: Int, change: (Session) -> Session) {
        if (forEpoch == epoch) session.update { change(it) }
    }

    private fun streamingOf(tracks: List<Track>, resolved: List<SongSource>): Set<String> =
        tracks.filterIndexed { i, _ -> !resolved[i].seekable }.map { it.id }.toSet()

    /** What the player is given for [this]: the [source] [TrackSources] chose, with the song's own details for the lock screen and notifications. */
    private fun Track.toItem(source: SongSource): LightAudioItem = LightAudioItem(
        source = when (source) {
            is SongSource.OnPhone -> LightAudioSource.FileSource(source.file)
            is SongSource.Streamed -> LightAudioSource.UrlSource(source.url)
        },
        metadata = LightMediaMetadata(title = title, artist = artistName, album = albumName, durationMs = durationSec * 1000L),
    )

    private fun List<Track>.toItems(resolved: List<SongSource>): List<LightAudioItem> = mapIndexed { i, track -> track.toItem(resolved[i]) }

    // ---- editing the queue ----

    /**
     * Applies what [QueueEdits] worked out: in place when the player holds exactly the queue and nothing is bringing it up to date
     * ([editInPlace]), otherwise by handing it the new list ([edit]).
     */
    private fun apply(edit: QueueEdit) {
        if (!editInPlace(edit)) edit(edit.queue, edit.playingIndex)
    }

    /** The player holds exactly the queue, and no hand-over, swap or append is under way that would be working from a different list. */
    private fun playerHoldsTheQueue(): Boolean =
        playerHoldsTheQueueBeforeAppends() && appendJob?.isActive != true

    /** As [playerHoldsTheQueue], except that appends still being resolved do not count against it: a further append just follows them. */
    private fun playerHoldsTheQueueBeforeAppends(): Boolean =
        (session.value.hold == Hold.WHOLE || (session.value.hold == Hold.PARTIAL && inPlaceSettling)) &&
            loneItem == null && syncJob?.isActive != true && !handOverLock.isLocked

    /**
     * Removes, moves and reorders by telling the player which items go and which move, so the song that is playing is not touched: no
     * pause, no re-prepare, no seek back to where it was (issue #23, which was the SDK's only edit being a whole new list). The queue
     * changes at once and the hold is [Hold.PARTIAL] while the player's own index catches up (it moves when songs before the playing
     * one go or a shuffle puts it first), then [Hold.WHOLE] again, so the screen never shows a row the player is not on.
     * Returns false for an edit that cannot be told that way, or when the player is not in a state to take it.
     */
    private fun editInPlace(edit: QueueEdit): Boolean {
        val order = edit.order ?: return false
        if (!playerHoldsTheQueue()) return false
        val before = session.value
        val playing = queueIndex()
        val newIndex = order.indexOf(playing)
        if (newIndex < 0 || order.any { it !in before.queue.indices }) return false
        val seq = ++editSeq
        inPlaceSettling = true
        session.update { it.copy(queue = edit.queue, pendingIndex = newIndex, hold = Hold.PARTIAL) }
        for (op in PlayerOps.plan(before.queue.size, order)) {
            when (op) {
                is PlayerOps.Op.Remove -> player.removeMediaItem(op.index)
                is PlayerOps.Op.Move -> player.moveMediaItem(op.from, op.to)
            }
        }
        scope.launch {
            withTimeoutOrNull(timing.swapIndexWaitMs) { player.currentMediaItemIndex.first { it == newIndex } }
            if (seq == editSeq) {
                inPlaceSettling = false
                session.update { if (it.hold == Hold.PARTIAL) it.copy(hold = Hold.WHOLE) else it }
            }
            checkpoint()
        }
        return true
    }

    /**
     * Adds [tracks] after the queue. The queue shows them at once; the player is given them as soon as they are on the phone, with
     * `addMediaItems` at the end, which leaves the song that is playing alone. (An append used to hand the player the whole new
     * list, so adding a song to the queue paused the one playing for a moment.) Appends wait for the one before them, and any other
     * edit made meanwhile hands the player the whole list instead, which already holds them.
     */
    private fun appendInPlace(tracks: List<Track>) {
        val forEpoch = epoch
        session.update { it.copy(queue = it.queue + tracks) }
        val previous = appendJob
        appendJob = scope.launch {
            // Songs dealt with so far, handed to the player or given up on: what is left is what an unexpected failure leaves behind.
            val dealtWith = BooleanArray(tracks.size)
            val failed = mutableListOf<Track>()
            var lastFailure: Throwable? = null
            try {
                previous?.join()
                // Each song goes to the player as soon as it is on the phone (the ones before it first), not all together when the slowest
                // has arrived: with endless play topping up while the person skips, the first of a batch can play seconds before the last.
                sources.resolveQueueEach(
                    tracks, 0, { forEpoch == epoch },
                    onFailed = { index, e ->
                        // One song could not be got (a download stalled or dropped). The others carry on. This one comes off the queue now,
                        // before the ones after it are handed over, so the queue shown and the player's stay in step; it is tried again below.
                        handOverLock.withLock { updateIf(forEpoch) { now -> now.copy(queue = now.queue.withoutLast(tracks[index])) } }
                        dealtWith[index] = true
                        failed += tracks[index]
                        lastFailure = e
                        AppLogger.d(TAG, "could not get \"${tracks[index].title}\" for the queue yet: ${loadFailureReason(e)}")
                    },
                ) { index, source ->
                    handOverLock.withLock {
                        withContext(NonCancellable) {
                            if (forEpoch != epoch) return@withContext
                            val one = listOf(tracks[index])
                            player.addMediaItems(Int.MAX_VALUE, one.toItems(listOf(source)))
                            updateIf(forEpoch) { it.copy(streaming = it.streaming + streamingOf(one, listOf(source))) }
                            dealtWith[index] = true
                            appendAttempts.remove(tracks[index].id)
                        }
                    }
                }
                if (forEpoch == epoch) checkpoint()
                if (forEpoch == epoch) {
                    if (failed.isNotEmpty()) retryAppendLater(failed, lastFailure ?: IOException("connection dropped"))
                    else if (appendRetries.isEmpty()) clearAppendError()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "could not add to the queue", e)
                val missing = tracks.filterIndexed { i, _ -> !dealtWith[i] }
                updateIf(forEpoch) { now ->
                    // Take back what was shown and never reached the player, if nothing has been put after it; either way say why.
                    val kept = if (missing.isNotEmpty() && now.queue.takeLast(missing.size) == missing) now.queue.dropLast(missing.size) else now.queue
                    now.copy(queue = kept, loadError = "$ADD_ERROR${loadFailureReason(e)}")
                }
                showAddErrorBriefly()
            }
        }
    }

    private fun List<Track>.withoutLast(track: Track): List<Track> {
        val at = indexOfLast { it === track }.takeIf { it >= 0 } ?: lastIndexOf(track)
        return if (at < 0) this else toMutableList().also { it.removeAt(at) }
    }

    // ---- quiet retries of songs that could not be got ----

    /** Songs that could not be added yet, waiting for another go (from [retryAppendLater]); they are not on the queue meanwhile. */
    private val appendRetries = mutableListOf<Track>()
    /** How many times each song has failed to be added, so a song that never arrives is given up on and said so. */
    private val appendAttempts = HashMap<String, Int>()
    private var appendRetryJob: Job? = null
    /** Set when a whole hand-over failed (the song that is playing could not be got): run again when the connection is back. */
    private var failedSync: (() -> Unit)? = null

    /**
     * A download that stalled or dropped is not a reason to tell the person anything yet: the connection usually comes back within
     * seconds (a cell handover, the VPN reconnecting). The songs are tried again after [Timing.appendRetryDelaysMs], and at once when the
     * connection returns ([retryAppendsNow]); only a song that fails every time is given up on, with one line saying why. Before
     * this, one stalled download threw away the whole batch with an error that stayed on screen (2026-12-20: 5 songs lost to a 76 s stall).
     */
    private fun retryAppendLater(failed: List<Track>, why: Throwable) {
        val giveUp = mutableListOf<Track>()
        for (t in failed) {
            val n = (appendAttempts[t.id] ?: 0) + 1
            appendAttempts[t.id] = n
            if (n > timing.appendRetryDelaysMs.size) giveUp += t else appendRetries += t
        }
        giveUp.forEach { appendAttempts.remove(it.id) }
        if (giveUp.isNotEmpty()) {
            AppLogger.e(TAG, "gave up adding ${giveUp.size} songs to the queue: ${loadFailureReason(why)}")
            session.update { it.copy(loadError = "$ADD_ERROR${loadFailureReason(why)}") }
            showAddErrorBriefly()
        }
        if (appendRetries.isEmpty() || appendRetryJob?.isActive == true) return
        val delayMs = timing.appendRetryDelaysMs[(appendRetries.maxOf { appendAttempts[it.id] ?: 1 } - 1).coerceIn(0, timing.appendRetryDelaysMs.lastIndex)]
        AppLogger.d(TAG, "will try again in ${delayMs / 1000} s to add: ${appendRetries.joinToString { "\"${it.title}\"" }}")
        appendRetryJob = scope.launch {
            delay(delayMs)
            retryAppendsNow()
        }
    }

    /**
     * The connection is back (or the wait is over): add the songs that could not be added, now. A song whose server is still marked
     * unreachable is not tried yet (it would come back as the "unreachable" placeholder, a dead entry in the queue: seen on the phone,
     * the reconnect landing 3 s before the server's own recheck); it is looked at again in [Timing.serverRecheckWaitMs], and that does not
     * count as one of its attempts.
     */
    fun retryAppendsNow() {
        failedSync?.let { failedSync = null; it() }
        if (appendRetries.isEmpty()) return
        appendRetryJob?.cancel()
        val (ready, waiting) = appendRetries.partition { isPlayable(it) }
        appendRetries.clear()
        appendRetries += waiting
        if (waiting.isNotEmpty()) {
            appendRetryJob = scope.launch {
                delay(timing.serverRecheckWaitMs)
                retryAppendsNow()
            }
        }
        if (ready.isEmpty()) return
        AppLogger.d(TAG, "trying again to add ${ready.size} songs to the queue")
        scope.launch { addToQueue(ready) }
    }

    private fun clearAppendError() {
        session.update { if (it.loadError?.startsWith(ADD_ERROR) == true) it.copy(loadError = null) else it }
    }

    /** A "couldn't add" line is news, not a standing fault (the music carries on): it goes after [Timing.addErrorShownMs], as the person is not asked to act on it. */
    private fun showAddErrorBriefly() {
        scope.launch {
            delay(timing.addErrorShownMs)
            clearAppendError()
        }
    }

    /**
     * Replaces the queue with [newQueue] keeping the song that is playing (at [explicitIndex] when the caller moved it, as a shuffle
     * does). The queue changes at once; the player follows through [requestSync]. If nothing has been given to the player there is
     * nothing to follow: editing a restored queue used to load the whole of it into the player (downloading every song) while
     * leaving the state as "not loaded", and to read the player's stale index 0 as the playing one.
     */
    private fun edit(newQueue: List<Track>, explicitIndex: Int? = null) {
        val before = session.value
        val currentIndex = explicitIndex ?: queueIndex().coerceIn(0, (newQueue.size - 1).coerceAtLeast(0))
        session.update { it.copy(queue = newQueue, pendingIndex = currentIndex) }
        if (before.hold == Hold.NOTHING) return
        requestSync(onFailure = {
            // A song that is not downloaded could not be fetched: put the queue back as it was rather than show one the player does not hold.
            session.update { now ->
                if (now.queue === newQueue) now.copy(queue = before.queue, pendingIndex = before.pendingIndex, loadError = "Edit failed: ${loadFailureReason(it)}")
                else now.copy(loadError = "Edit failed: ${loadFailureReason(it)}")
            }
        })
    }

    /**
     * Appends [tracks] after the queue instead of replacing it. If nothing is queued yet, this is a play from index 0. A queue still
     * being restored from disk looks empty, so this waits for that first (without it, the first "add to queue" after the app
     * started took the empty branch, started playing and threw away the saved queue: a saved 35-track queue became 1, 2026-09-19).
     */
    suspend fun addToQueue(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        awaitQueueRestored()
        val current = session.value.queue
        when {
            current.isEmpty() -> play(tracks, 0)
            // Appends chain on each other, so they only need the player to hold the queue as it was before the first of them.
            playerHoldsTheQueueBeforeAppends() -> appendInPlace(tracks)
            else -> QueueEdits.append(current, tracks)?.let { edit(it.queue, it.playingIndex) }
        }
    }

    /** [addToQueue] on this queue's own scope, for a caller that is not a suspend function and must not depend on a screen's scope. [onDone] runs after the tracks are queued. */
    fun addToQueueAsync(tracks: List<Track>, onDone: () -> Unit = {}) {
        scope.launch {
            addToQueue(tracks)
            onDone()
        }
    }

    /** Suspends until the saved queue has been restored (or restore was skipped), for at most [Timing.restoreWaitMs]. */
    suspend fun awaitQueueRestored() {
        withTimeoutOrNull(timing.restoreWaitMs) { restoreDone.await() }
    }

    /**
     * Drops every other song, past and upcoming, but leaves what is playing alone: like removal and reordering, clearing is not a
     * skip. An earlier version wiped the queue and stopped playback too, which is not what "clear queue" means while something plays.
     */
    fun clear() {
        QueueEdits.clear(session.value.queue, queueIndex())?.let { apply(it) }
    }

    /**
     * Removes the song that is playing, which [removeAt] and [clear] deliberately do not (that is a skip, and they are edits). It is
     * the only way to get rid of the song "Clear queue" leaves behind, and so the only way to end up with an empty queue.
     *
     * What plays afterwards is the song that followed it, if the queue was playing and one follows. Paused, nothing starts: the queue is
     * left on that song, not loaded, as a restored queue is, so removing a song never starts music by itself. When none follows, playback
     * stops and the queue is left on its new last song; when it was the only song the queue is empty (shuffle, repeat and endless play stay as they were).
     */
    fun removePlaying() {
        val s = session.value
        if (s.queue.isEmpty()) return
        val index = queueIndex().coerceIn(0, s.queue.lastIndex)
        val rest = s.queue.filterIndexed { i, _ -> i != index }
        val target = index.coerceAtMost((rest.size - 1).coerceAtLeast(0))
        if (shownPlaying() && index <= rest.lastIndex) {
            playAsync(rest, target)
            return
        }
        supersede()
        player.pause()
        preShuffleOrder = null
        restoredPositionMs = 0L
        if (rest.isEmpty()) art.value = null
        session.update { it.copy(queue = rest, pendingIndex = target, hold = Hold.NOTHING, loading = false, holdingPlaying = null, streaming = emptySet(), loadError = null) }
        checkpoint()
    }

    /**
     * Removes the upcoming song at [index]. Only indices after the playing one are eligible: removing "the current song" would mean
     * deciding what plays next, which is a skip, not a queue edit.
     */
    fun removeAt(index: Int) {
        QueueEdits.removeAt(session.value.queue, queueIndex(), index)?.let { apply(it) }
    }

    /**
     * Drops the songs after the one playing that match [which], once any song still being added has reached the player, then calls
     * [then]. An edit made while an add is under way cannot be done in place and hands the player the whole list instead, which
     * stalls what is playing and the skips pressed meanwhile; waiting for the add to land first keeps it a plain removal.
     */
    fun removeUpcomingWhenSettled(which: (Track) -> Boolean = { true }, then: () -> Unit = {}) {
        scope.launch {
            // Wait until the player can take a plain removal. Another add or a rebuild may start while this waits (endless play tops up
            // on its own), and an edit made then would hand the player the whole list, which is how the screen and the player drifted apart.
            var waitedMs = 0L
            while (true) {
                appendJob?.join()
                if (playerHoldsTheQueue()) break
                if (waitedMs >= SETTLE_WAIT_MS) { then(); return@launch } // never settled: leave the songs rather than force a rebuild
                delay(SETTLE_POLL_MS)
                waitedMs += SETTLE_POLL_MS
            }
            val queue = session.value.queue
            for (i in queue.lastIndex downTo queueIndex() + 1) if (which(queue[i])) removeAt(i)
            then()
        }
    }

    /** Drops [serverId]'s upcoming songs, for a server that was removed and can no longer be fetched from. The playing song stays whichever server it is from. */
    fun removeServer(serverId: String) {
        QueueEdits.removeServer(session.value.queue, queueIndex(), serverId)?.let { apply(it) }
    }

    /** Moves the song at [index] by [delta] slots; the song just before or after the playing one can swap past it. The playing song itself is not moved (see [QueueEdits.move]). */
    fun move(index: Int, delta: Int) {
        QueueEdits.move(session.value.queue, queueIndex(), index, delta)?.let { apply(it) }
    }

    /**
     * Patches [trackId]'s favorite flag in the queue in place: metadata only, the player is not touched, so it cannot cause the
     * reorder-style pause (issue #23). The queue is a snapshot taken at play time and nothing else re-syncs an already-queued song's
     * stale flag (the Now Playing star did not update after a favorite toggle, issue #8).
     */
    fun updateFavorite(trackId: String, isFavorite: Boolean) {
        session.update { s -> s.copy(queue = s.queue.map { if (it.id == trackId) it.copy(isFavorite = isFavorite) else it }) }
    }

    // ---- shuffle and repeat ----

    /**
     * Shuffles the whole queue, already-played songs included: an already-played song can come back around. Only the song playing
     * right now stays put (it cannot retroactively un-play), moving to the front with everything else reshuffled behind it. The
     * whole queue's order is captured so turning shuffle off restores it exactly, with the playing song wherever it falls in that
     * order; a song added or removed while shuffled is dropped if gone and appended if new. Mutually exclusive with repeat-one:
     * "what is shuffled next" is meaningless when nothing advances past the current song.
     */
    fun setShuffle(enabled: Boolean) {
        if (session.value.shuffle == enabled) return
        session.update { it.copy(shuffle = enabled, repeatMode = if (enabled && it.repeatMode == RepeatMode.REPEAT_TRACK) RepeatMode.OFF else it.repeatMode) }
        applyShuffle(enabled)
        checkpoint()
    }

    /** Repeat-one and shuffle are mutually exclusive: switching into repeat-one turns shuffle off and restores the queue's order. */
    fun setRepeatMode(mode: RepeatMode) {
        val turnsShuffleOff = mode == RepeatMode.REPEAT_TRACK && session.value.shuffle
        // Endless play never reaches the end repeat-all wraps at, and repeat-one never leaves the song: choosing a repeat mode is choosing not to be endless.
        session.update { it.copy(repeatMode = mode, shuffle = if (turnsShuffleOff) false else it.shuffle, endlessPlay = it.endlessPlay && mode == RepeatMode.OFF) }
        if (turnsShuffleOff) applyShuffle(false)
        checkpoint()
    }

    /** Endless play and repeat are exclusive: switching it on turns repeat off (shuffle may stay). The songs it adds are [addToQueue]'s business, see [EndlessPlay]. */
    fun setEndlessPlay(enabled: Boolean) {
        if (session.value.endlessPlay == enabled) return
        session.update { it.copy(endlessPlay = enabled, repeatMode = if (enabled) RepeatMode.OFF else it.repeatMode) }
        checkpoint()
    }

    private fun applyShuffle(enabled: Boolean) {
        val queue = session.value.queue
        if (enabled) {
            val shuffled = QueueEdits.shuffle(queue, queueIndex()) ?: return
            preShuffleOrder = shuffled.originalOrder
            apply(shuffled.edit)
        } else {
            val order = preShuffleOrder ?: return // shuffle was never really applied: nothing to restore
            if (queue.size > 1) preShuffleOrder = null
            QueueEdits.unshuffle(queue, queueIndex(), order)?.let { apply(it) }
        }
    }

    // ---- transport ----

    /**
     * Ordinary pause/play toggle, except when the player holds nothing for the queue (right after a restore, issue #27): the first
     * press has to load it, with the saved position applied afterwards, rather than pause/play a player that has nothing loaded.
     */
    fun togglePlayPause() {
        val s = session.value
        if (s.queue.isNotEmpty() && s.hold == Hold.NOTHING) {
            val startIndex = s.pendingIndex.coerceIn(0, s.queue.lastIndex)
            val resumePositionMs = restoredPositionMs
            restoredPositionMs = 0L
            scope.launch {
                play(s.queue, startIndex)
                if (resumePositionMs > 0L) {
                    withTimeoutOrNull(timing.durationWaitMs) { player.durationMs.first { it > 0L } }
                    player.seekTo(resumePositionMs)
                }
            }
            return
        }
        when {
            // What the person sees, not the player's own flag: for about a second after a hand-over the player reports "not
            // playing" while the icon still shows playing, and a press then took the "play" branch instead of pausing.
            shownPlaying() -> {
                // The person's own pause wins over any hand-over still holding the icon.
                session.update { it.copy(holdingPlaying = null) }
                player.pause()
                checkpoint()
            }
            player.error.value != null -> {
                // After a playback error the player sits idle until it is prepared again, so a bare play() does nothing (pressing
                // play left the error on screen for good, issue #50). Start the current song again, as tapping it in the queue does.
                val now = snapshot()
                if (now.currentIndex in now.queue.indices) playAsync(now.queue, now.currentIndex) else player.play()
            }
            else -> player.play()
        }
    }

    /** The player's own volume (per-song normalization); see [QueuePlayer.setVolume]. */
    fun setVolume(volume: Float) = player.setVolume(volume)

    /** Pauses if playing, and says whether it did: a sleep timer firing after a manual pause stays paused. */
    fun pauseIfPlaying(): Boolean {
        if (!player.isPlaying.value) return false
        player.pause()
        checkpoint()
        return true
    }

    fun pause() = player.pause()

    /** Starts the playing song again from 0:00 (repeat-one). */
    fun restartTrack() {
        player.seekTo(0)
        if (!player.isPlaying.value) player.play()
    }

    // Ignored while the song is a stream the player cannot seek in (the screen dims the buttons; this covers a headset button or
    // anything else that gets here), rather than restarting it or doing nothing to no visible effect.
    fun skipBack() { if (currentSongCanSeek()) player.skipBack() }
    fun skipForward() { if (currentSongCanSeek()) player.skipForward() }

    private fun currentSongCanSeek(): Boolean = session.value.let { it.queue.getOrNull(queueIndex())?.id !in it.streaming }

    fun seekTo(ms: Long) = player.seekTo(ms)

    /**
     * The player's own skip knows nothing about repeat-all, so "next" on the last song did nothing (reported live, 2026-09-18): it
     * wraps to the start. And while the player holds only part of the queue (the song that is starting, before the rest is handed
     * over, which can take a minute on a weak link) its own skip has nothing to skip to, so "next" did nothing at all: the next
     * song is played instead.
     */
    fun skipToNext() {
        val s = session.value
        val index = queueIndex()
        when {
            s.repeatMode == RepeatMode.REPEAT_QUEUE && index == s.queue.lastIndex -> wrapToStart()
            s.hold != Hold.WHOLE -> if (index + 1 in s.queue.indices) playAsync(s.queue, index + 1)
            else -> player.skipToNext()
        }
    }

    /**
     * Repeat-all came round (the last song ended, or next was pressed on it): play the queue again from the first song that plays.
     * Nothing happens when no song in it does.
     */
    fun wrapToStart() {
        val s = session.value
        (Advance.after(s.queue, s.queue.lastIndex, RepeatMode.REPEAT_QUEUE, isPlayable) as? Step.WrapTo)?.let { playAsync(s.queue, it.index) }
    }

    /** The other direction: "previous" on the first song under repeat-all wraps to the last, and while the player holds only part of the queue it goes back a song, or restarts this one when it is well into it, as the player's own skip does. */
    fun skipToPrevious() {
        val s = session.value
        val index = queueIndex()
        // Previous is first "back to the start of this song" once it is well in, on any song and whatever holds the queue (the player's own
        // skip left it playing on for the first song, which has nothing before it); only then does it go to the song before.
        val wellIn = player.positionMs.value > PREVIOUS_RESTARTS_AFTER_MS && currentSongCanSeek()
        when {
            wellIn -> player.seekTo(0)
            s.repeatMode == RepeatMode.REPEAT_QUEUE && index == 0 -> (Advance.before(s.queue, index, s.repeatMode, isPlayable) as? Step.WrapTo)?.let { playAsync(s.queue, it.index) }
            index == 0 -> player.seekTo(0)
            s.hold != Hold.WHOLE -> playAsync(s.queue, index - 1)
            else -> player.skipToPrevious()
        }
    }

    /**
     * Jumps to the song at [index] of the queue (tapping a row in the queue view, issue #28). The player has no "jump to queue
     * position N" (light-sdk#217), so this is a play of the same queue at a new index, from 0:00.
     */
    fun jumpToAsync(index: Int) {
        val current = session.value.queue
        if (index !in current.indices) return
        playAsync(current, index)
    }

    // ---- saving, restoring, resetting ----

    /**
     * Puts back what was saved: a restore only reads, it never touches the player and fetches nothing, so every screen can show the
     * restored song and modes at once without a cold-start network fetch nobody asked for. Its art comes from the album lookup: the
     * hint is not saved, because a saved one cannot say which song it was for (#77). The player is loaded when the person
     * presses play ([togglePlayPause]).
     */
    fun restore(restored: RestoredPlayback) {
        session.update { it.copy(queue = restored.tracks, pendingIndex = restored.index, shuffle = restored.shuffle, repeatMode = restored.repeatMode, endlessPlay = restored.endlessPlay) }
        restoredPositionMs = restored.positionMs
    }

    /** Tells [awaitQueueRestored] that restoring has finished or was skipped. */
    fun restoreFinished() {
        restoreDone.complete(Unit)
    }

    /** What to save right now, or null while nothing is loaded: there is nothing new to save, and the player's own index and position are not the queue's yet. */
    fun saveable(): PlaybackStateRepository.Saved? {
        val s = session.value
        if (s.hold == Hold.NOTHING || s.queue.isEmpty()) return null
        return PlaybackStateRepository.Saved(
            currentIndex = queueIndex().coerceIn(0, s.queue.lastIndex),
            positionMs = player.positionMs.value,
            shuffle = s.shuffle,
            repeatMode = s.repeatMode,
            endlessPlay = s.endlessPlay,
        )
    }

    /** Shows [text] as the reason loading failed, for a failure nothing else caught. */
    fun noteFailure(text: String) {
        session.update { it.copy(loadError = text) }
    }

    /**
     * Stops playback and forgets everything, for "Clear all local data": the playing song's file may have just been deleted, so
     * playing on would error out or keep going from an already-buffered chunk that can never be seeked or replayed. It supersedes
     * what is in flight, so a hand-over started before the reset cannot bring the queue back (#64: a run documented as 30 to 100
     * seconds could put the queue back after "Clear all local data").
     */
    fun reset() {
        recheckBeforePlay?.cancel()
        supersede()
        player.pause()
        session.value = Session()
        art.value = null
        preShuffleOrder = null
        restoredPositionMs = 0L
    }

    fun release() = player.release()

    private companion object {
        /** The longest a tap on a song that looks unreachable waits for its server to answer before the song is skipped. */
        const val RECHECK_BEFORE_PLAY_MS = 3_000L
        const val SETTLE_WAIT_MS = 4_000L
        const val SETTLE_POLL_MS = 50L
        const val TAG = "PlayQueue"
        const val ADD_ERROR = "Add failed: "
        const val LOAD_ERROR = "Load failed: "

        /** The player's own "previous" restarts the song instead of going back once it is this far in. */
        const val PREVIOUS_RESTARTS_AFTER_MS = 3_000L

        /** Songs are filled in around the playing one only while it has at least this long to go (see [fillInAroundPlayingSong]). */
        const val IN_PLACE_MIN_REMAINING_MS = 3_000L
    }
}
