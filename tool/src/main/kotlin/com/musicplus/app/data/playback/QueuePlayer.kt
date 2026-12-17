package com.musicplus.app.data.playback

import com.thelightphone.sdk.audio.LightAudioError
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioPlayer
import kotlinx.coroutines.flow.StateFlow

/**
 * The player, as far as the queue is concerned: what it is doing (live values) and the few things it can be told. The SDK's
 * [LightAudioPlayer] is a final class with an internal constructor, so it cannot be faked or subclassed; this is the seam where a
 * test's fake player and the real one meet ([LightQueuePlayer]).
 *
 * Behaviours of the real player that everything above this depends on, each confirmed on the phone:
 * - [setMediaQueue] replaces the whole list; there is no incremental append or jump. It resets [durationMs] to 0 at once (the new
 *   item has not been probed), [positionMs] to 0, and makes [isPlaying] drop out and come back over about 0.8 s.
 * - [seekTo] clamps to the duration and an unknown duration is 0, so a seek made before the new item's duration is known lands at 0.
 * - [currentMediaItemIndex] is an index into the list the player holds, not into the app's queue.
 */
interface QueuePlayer {
    val currentMediaItemIndex: StateFlow<Int>
    val isPlaying: StateFlow<Boolean>
    val positionMs: StateFlow<Long>
    val durationMs: StateFlow<Long>
    val error: StateFlow<LightAudioError?>

    suspend fun awaitReady(): Boolean

    /** This player's own volume, 0..1 (turn down only; it does not touch the phone's volume). Used for per-song normalization. */
    fun setVolume(volume: Float) {}

    fun setMediaQueue(items: List<LightAudioItem>, startIndex: Int, startPositionMs: Long = 0L)

    /**
     * Inserts [items] at [index] in one update, shifting later items back, without touching the item that is playing: no pause, no
     * re-prepare (SDK 0.4.x). Inserting before the current item moves its index; [currentMediaItemIndex] follows.
     */
    fun addMediaItems(index: Int, items: List<LightAudioItem>)

    /** Removes the item at [index] (never the one that is playing, for the edits the app makes); later items shift forward. */
    fun removeMediaItem(index: Int)

    /** Moves the item at [fromIndex] to [toIndex] without interrupting what is playing (SDK 0.4.x). */
    fun moveMediaItem(fromIndex: Int, toIndex: Int)
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    fun skipBack()
    fun skipForward()
    fun skipToNext()
    fun skipToPrevious()
    fun release()
}

/** The SDK's player behind [QueuePlayer]: every call is passed straight through. */
class LightQueuePlayer(private val player: LightAudioPlayer) : QueuePlayer {
    override val currentMediaItemIndex get() = player.currentMediaItemIndex
    override val isPlaying get() = player.isPlaying
    override val positionMs get() = player.positionMs
    override val durationMs get() = player.durationMs
    override val error get() = player.error

    override suspend fun awaitReady() = player.awaitReady()
    override fun setMediaQueue(items: List<LightAudioItem>, startIndex: Int, startPositionMs: Long) = player.setMediaQueue(items, startIndex, startPositionMs)
    override fun addMediaItems(index: Int, items: List<LightAudioItem>) = player.addMediaItems(index, items)
    override fun removeMediaItem(index: Int) = player.removeMediaItem(index)
    override fun moveMediaItem(fromIndex: Int, toIndex: Int) = player.moveMediaItem(fromIndex, toIndex)
    override fun setVolume(volume: Float) { player.volume = volume }
    override fun play() = player.play()
    override fun pause() = player.pause()
    override fun seekTo(ms: Long) = player.seekTo(ms)
    // The SDK dropped skipBack()/skipForward() (0.4.x); the 15 s step is ours now, clamped to the item.
    override fun skipBack() = player.seekTo((player.positionMs.value - SKIP_MS).coerceAtLeast(0L))
    override fun skipForward() {
        val duration = player.durationMs.value
        val target = player.positionMs.value + SKIP_MS
        player.seekTo(if (duration > 0) target.coerceAtMost(duration) else target)
    }
    override fun skipToNext() = player.skipToNext()
    override fun skipToPrevious() = player.skipToPrevious()
    override fun release() = player.release()
}

private const val SKIP_MS = 15_000L
