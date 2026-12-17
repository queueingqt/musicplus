package com.musicplus.app.data.curation

import com.musicplus.app.PlaybackState

/** What happened to a song that was playing. [heardMs] is time actually played (a seek or pause adds nothing); [durationMs] the song's length. */
sealed interface SongOutcome {
    val trackId: String
    val heardMs: Long
    val durationMs: Long

    /** The person moved on (skip to next or previous) before the song finished. */
    data class Skipped(override val trackId: String, override val heardMs: Long, override val durationMs: Long) : SongOutcome

    /** The song played to (nearly) its end. */
    data class Finished(override val trackId: String, override val heardMs: Long, override val durationMs: Long) : SongOutcome
}

/**
 * Turns a stream of [PlaybackState] into [SongOutcome]s, pure like [com.musicplus.app.data.playback.ListenTracker] (fed states and a clock, no player).
 *
 * A song is **skipped** when it stops being the current one inside the same play, while it had really been playing (heard time above
 * zero) and its position was not within [END_TOLERANCE_MS] of its end. It is **finished** when it ends in that tolerance. Not counted at all:
 *  - a new play ([beginPlay], a tap on a song in a list): the person chose, that is not a skip;
 *  - a song that never played (the error handler stepping past an unreachable one): heard time zero.
 * Heard time is progress that kept pace with the clock while playing, the rule [com.musicplus.app.data.playback.ListenTracker] uses.
 */
class SkipTracker(private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private var epoch = 0
    private var current: InProgress? = null

    private class InProgress(val trackId: String, val epoch: Int, s: PlaybackState, nowMs: Long) {
        var heardMs = 0L
        var lastPositionMs = s.positionMs
        var durationMs = s.durationMs
        private var lastAtMs = nowMs
        private var lastPlaying = s.isPlaying

        fun hear(s: PlaybackState, nowMs: Long) {
            if (lastPlaying && s.isPlaying) {
                val moved = s.positionMs - lastPositionMs
                if (moved in 1..(nowMs - lastAtMs + PACE_TOLERANCE_MS)) heardMs += moved
            }
            lastPositionMs = s.positionMs
            lastAtMs = nowMs
            lastPlaying = s.isPlaying
            if (s.durationMs > 0) durationMs = s.durationMs
        }
    }

    /** A new play began (a tap on a song, a queue jump): what was playing is not skipped, the person replaced it. */
    fun beginPlay() {
        epoch++
    }

    fun observe(s: PlaybackState): SongOutcome? {
        val track = s.currentTrack
        val nowMs = clockMs()
        var outcome: SongOutcome? = null
        current?.let { c ->
            if (track?.id != c.trackId || epoch != c.epoch) {
                // The position carried by the state that first shows the new song is not the old song's: use the one seen before.
                outcome = outcomeOf(c, sameEpoch = epoch == c.epoch)
                current = null
            } else {
                c.hear(s, nowMs)
            }
        }
        if (track != null && current == null && s.isPlaying && s.durationMs > 0L) current = InProgress(track.id, epoch, s, nowMs)
        return outcome
    }

    private fun outcomeOf(c: InProgress, sameEpoch: Boolean): SongOutcome? {
        if (!sameEpoch || c.heardMs <= 0L || c.durationMs <= 0L) return null
        val nearEnd = c.lastPositionMs >= c.durationMs - END_TOLERANCE_MS
        return if (nearEnd) SongOutcome.Finished(c.trackId, c.heardMs, c.durationMs) else SongOutcome.Skipped(c.trackId, c.heardMs, c.durationMs)
    }

    companion object {
        /** A song whose last seen position was this close to its end finished rather than was skipped (covers a gapless hand-over and coarse position ticks). */
        const val END_TOLERANCE_MS = 4_000L
        const val PACE_TOLERANCE_MS = 1_000L
    }
}
