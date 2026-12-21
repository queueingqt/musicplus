package com.musicplus.app.data.playback

import com.musicplus.app.Track
import com.musicplus.app.data.AppLogger
import com.musicplus.app.data.ServerScope
import com.thelightphone.sdk.audio.LightAudioErrorKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch

/**
 * Carries out what [ErrorRecovery] decides about a player error (issues #47 and #50): retry the song once, or skip one that cannot be
 * played and say so. The policy is [ErrorRecovery]'s and where to go is [Advance]'s; this is the glue that used to sit in
 * `PlaybackRepository`, where nothing could drive it without a real player. It works on a [PlayQueue], so a test drives it with the fake one.
 *
 * A retry is launched, so a later error is not held up behind the delay, and it reads the queue again once the delay is over: a jump, an
 * edit or a new play made in the meantime is the person's, and replaying the queue as it was would overwrite it.
 */
class PlayerErrorHandler(
    private val scope: CoroutineScope,
    private val queue: PlayQueue,
    private val isPlayable: (Track) -> Boolean,
    private val onServerUnreachable: (serverId: String) -> Unit,
    private val notify: (String) -> Unit,
    /** The queue has nothing left that can be played, and the player was stopped: endless play can still find something. */
    private val onNothingPlayable: () -> Unit = {},
    private val recovery: ErrorRecovery = ErrorRecovery(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val retryDelayMs: Long = RETRY_DELAY_MS,
    private val reconnectSettleMs: Long = RECONNECT_SETTLE_MS,
    /** What is on the phone for a song, for the log when it fails (see [SongFileReport]). Runs off the caller's thread: it reads the disk. */
    private val describeSong: suspend (Track) -> String = { "" },
) {
    /** The song being retried and how it first failed, kept so the log says how the retry ended (a retry that works would otherwise leave no trace of why it was needed). */
    private var retrying: Pair<String, String>? = null

    /** A song that stopped partway on a source error, and where: it is carried on from there when the connection is back (see [onReconnected]). */
    private data class Stalled(val trackId: String, val positionMs: Long)
    private var stalled: Stalled? = null
    private var resumeJob: Job? = null

    fun start() {
        scope.launch { queue.playerError.collect { err -> if (err != null) handle(err.kind, err.diagnostic, err.itemIndex) } }
        // Audio playing again ends the run of skipped songs.
        scope.launch {
            queue.isPlaying.collect {
                if (it) {
                    recovery.onPlaying()
                    stalled = null
                    retrying?.let { (id, first) -> AppLogger.d(TAG, "retry of $id worked: audio is playing again (first failure: $first)") }
                    retrying = null
                }
            }
        }
    }

    private fun handle(kind: LightAudioErrorKind, diagnostic: String, itemIndex: Int?) {
        val s = queue.snapshot()
        val track = s.currentTrack
        // The player says which of ITS items failed; the one the screen shows is the queue's idea of "current", and the two can differ
        // while a hand-over or an edit is under way. The position and duration are the player's, so they belong to the failing item.
        val item = itemIndex?.let { s.queue.getOrNull(it) }
        val itemNote = if (item != null && item.id != track?.id) " erroredItem=${item.id} \"${item.title}\" (queue index $itemIndex)" else ""
        val first = "$diagnostic at ${s.positionMs}ms of ${s.durationMs}ms, playing=${s.isPlaying}, loading=${s.isLoading}"
        AppLogger.e(
            TAG,
            "player error $kind: $diagnostic (item $itemIndex); track=${track?.id} \"${track?.title}\" queueIndex=${s.currentIndex} of ${s.queue.size} position=${s.positionMs}ms durationMs=${s.durationMs} playing=${s.isPlaying} loading=${s.isLoading}$itemNote",
        )
        (item ?: track)?.takeIf { AppLogger.isOn }?.let { t ->
            scope.launch(Dispatchers.IO) { AppLogger.e(TAG, "files for ${t.id} at the error: ${describeSong(t)}") }
        }
        val fault = PlayerFault(isSourceError = kind == LightAudioErrorKind.Source, diagnostic = diagnostic)
        if (track != null && recovery.indicatesUnreachableServer(fault)) ServerScope.serverOf(track.id)?.let(onServerUnreachable)
        when (val decision = recovery.decide(fault, s, s.repeatMode, isPlayable, nowMs())) {
            Recovery.None -> {
                // Nothing to retry or skip, and the song stopped: a stream cut off midway, or a failure past the start of the song. It
                // used to stay stopped until the person paused, checked the connection and skipped back and forth. It is carried on
                // from where it stopped when the connection is back, or after a wait if it never went away.
                if (fault.isSourceError && track != null && "FILE_NOT_FOUND" !in diagnostic) {
                    stalled = Stalled(track.id, s.positionMs)
                    scheduleResume()
                }
            }
            is Recovery.GiveUp -> {
                retrying?.let { (id, firstFailure) -> AppLogger.e(TAG, "retry of $id failed too (first failure: $firstFailure; second: $first)") }
                retrying = null
                // Failed again right after its retry, and the error does not say why: treat its server as unreachable (it is re-checked
                // every 30 s and by any request that succeeds), so a song with no copy on the phone is skipped instead of sitting on an error.
                ServerScope.serverOf(decision.track.id)?.let(onServerUnreachable)
                val next = recovery.skipPast(s, s.repeatMode, isPlayable)
                if (next is Recovery.Skip) skip(next, s.queue)
            }
            is Recovery.Skip -> skip(decision, s.queue)
            Recovery.Retry -> {
                AppLogger.d(TAG, "auto-retrying ${track?.id} once after $diagnostic")
                track?.let { retrying = it.id to first }
                scope.launch {
                    delay(retryDelayMs)
                    val now = queue.snapshot()
                    if (ErrorRecovery.retryStillApplies(s, now)) queue.playAsync(now.queue, now.currentIndex)
                }
            }
        }
    }

    /** The connection is back: carry on a song that stopped for want of it, in a moment (the network needs a second to carry traffic). */
    fun onReconnected() {
        if (stalled == null) return
        resumeJob?.cancel()
        resumeJob = scope.launch {
            delay(reconnectSettleMs)
            resume()
        }
    }

    private fun scheduleResume() {
        resumeJob?.cancel()
        resumeJob = scope.launch {
            for (wait in RESUME_WAITS_MS) {
                delay(wait)
                if (!resume()) return@launch
            }
        }
    }

    /**
     * Plays the stalled song again, from where it stopped when it can seek. False when there is nothing left to do: the person moved on,
     * paused or started something else (the error is gone from the player), or the song is playing.
     */
    private suspend fun resume(): Boolean {
        val st = stalled ?: return false
        val now = queue.snapshot()
        if (now.isPlaying || now.currentTrack?.id != st.trackId || queue.playerError.value == null) {
            stalled = null
            return false
        }
        AppLogger.d(TAG, "carrying on \"${now.currentTrack?.title}\" (${st.trackId}) from ${st.positionMs}ms after it stopped")
        queue.play(now.queue, now.currentIndex)
        if (st.positionMs > MIN_RESUME_POSITION_MS && queue.snapshot().canSeek) {
            withTimeoutOrNull(RESUME_SEEK_WAIT_MS) { queue.isPlaying.first { it } }
            queue.seekTo(st.positionMs)
        }
        return true
    }

    /** The song that just failed cannot be played (its server is off or unreachable and the phone has no copy): say so briefly and carry out the move. */
    private fun skip(skip: Recovery.Skip, songs: List<Track>) {
        when (val move = skip.move) {
            SkipMove.Stop -> {
                AppLogger.d(TAG, "nothing left to play in the queue, stopping")
                queue.pause()
                notify("Server not reachable")
                onNothingPlayable()
            }
            is SkipMove.To -> {
                AppLogger.d(TAG, "skipping \"${skip.track.title}\" (${skip.track.id}): its server is not reachable")
                notify("Skipped \"${skip.track.title}\": server not reachable")
                queue.jumpToAsync(move.index)
            }
            is SkipMove.WrapTo -> {
                AppLogger.d(TAG, "skipping \"${skip.track.title}\" (${skip.track.id}): its server is not reachable")
                notify("Skipped \"${skip.track.title}\": server not reachable")
                queue.playAsync(songs, move.index)
            }
        }
    }

    private companion object {
        /** How long after the failure to try carrying on if the connection never visibly dropped: a blip on the server's side. */
        val RESUME_WAITS_MS = longArrayOf(15_000, 60_000, 180_000)
        const val RECONNECT_SETTLE_MS = 2_000L
        const val MIN_RESUME_POSITION_MS = 3_000L
        const val RESUME_SEEK_WAIT_MS = 10_000L
        const val TAG = "PlaybackRepository"
    }
}
