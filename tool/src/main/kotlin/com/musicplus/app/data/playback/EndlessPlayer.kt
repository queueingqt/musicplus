package com.musicplus.app.data.playback

import com.musicplus.app.PlaybackState
import com.musicplus.app.Track
import com.musicplus.app.data.AppLogger
import com.musicplus.app.data.curation.EndlessCuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlin.random.Random

/** Where endless play's candidates come from: given the queue as it is, songs that could follow it. */
fun interface SuggestionSource {
    suspend fun candidates(queue: List<Track>): List<Candidate>
}

/**
 * The library's candidates always, plus the server's when it answers within [remoteWaitMs]: a slow or failing server costs at most that
 * wait and never the local songs. The two are fetched at once.
 */
fun combinedSource(local: SuggestionSource, remote: SuggestionSource, remoteWaitMs: Long): SuggestionSource = SuggestionSource { queue ->
    coroutineScope {
        val server = async {
            try {
                withTimeoutOrNull(remoteWaitMs) { remote.candidates(queue) }.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("EndlessPlayer", "the server's suggestions failed", e)
                emptyList()
            }
        }
        local.candidates(queue) + server.await()
    }
}

/**
 * Endless play, wired: watches the playback state, and when [EndlessPlay] says the queue is running low asks the [source] for
 * candidates, has [Suggestions] choose, and adds them with [addToQueue] (the ordinary "add to queue", so the player, the saved queue
 * and the fetch order all behave as for a song the person added). Never touches the player.
 *
 * The queue can change under a request (the person plays an album); then what was chosen was for the old queue and is dropped, and
 * the request is cancelled without counting as a miss. A request that fails or finds nothing is a miss, and [EndlessPlayGate] makes
 * the next one wait.
 */
class EndlessPlayer(
    private val scope: CoroutineScope,
    private val source: SuggestionSource,
    private val playable: (Track) -> Boolean,
    /** The state as it is now, to see whether what was chosen still fits. */
    private val snapshot: () -> PlaybackState,
    private val addToQueue: suspend (List<Track>) -> Unit,
    /** What the play history knows of these songs (scoped ids): the popularity and "heard lately" signals [Suggestions] weighs. Songs never heard are simply absent. */
    private val history: suspend (Collection<String>) -> Map<String, PlayStat> = { emptyMap() },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** The calendar clock, for "how long ago" against the history's timestamps; [clockMs] is the steady one the backoff runs on. */
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val random: Random = Random.Default,
    private val gate: EndlessPlayGate = EndlessPlayGate(),
    /** Starts the queue's song at this index: used only by [rescue], when the player has stopped and something new can take over. */
    private val startAt: (Int) -> Unit = {},
    /** Matches suggestions to the music before them (genre family, energy) and, when asked to, to the person's skips. Null: ranking as before. */
    private val curation: EndlessCuration? = null,
    /**
     * Songs that can be played again when nothing new can: what the phone holds (downloads) and what has already played in this queue.
     * Asked only when the source gave nothing that could be added, so the music carries on (offline, or a library played through)
     * instead of stopping; the history still puts the songs heard longest ago first.
     */
    private val replay: suspend (PlaybackState) -> List<Candidate> = { emptyList() },
    /** Emits whenever what can be played changes without the queue changing (a server goes or comes back, a stream copy appears or is dropped). */
    private val availabilityChanges: Flow<Unit> = emptyFlow(),
    /** Waits [ms] (the gate's wait out of a miss); a test hands in one it controls. */
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    /** What was added lately, so a song the person took out of the queue is not put straight back. Newest last. */
    private val recent = ArrayDeque<String>()
    private var wasOn = false

    /** Whether endless play put this song on the queue (as opposed to the person): what the skip log needs to know. */
    fun addedByEndless(id: String): Boolean = id in recent

    fun start(state: Flow<PlaybackState>): Job = scope.launch {
        launch { availabilityChanges.collect { evaluate(snapshot()) } }
        state.collect { onState(it) }
    }

    private var lastQueue: List<Track>? = null
    private var lastIndex = -1
    private var lastPlaying = false
    private var lastEndless = false

    private fun onState(s: PlaybackState) {
        // The state arrives with every position tick (four a second), and "how many playable songs are ahead" looks at the disk for each of
        // them. That can only change when the queue, the song or play/pause does (here), or when what can be played does without any of
        // them (a server drops, a copy appears or goes): [availabilityChanges] says so, and calls [evaluate] itself.
        val changed = s.queue !== lastQueue || s.currentIndex != lastIndex || s.isPlaying != lastPlaying || s.endlessPlay != lastEndless
        if (!changed) return
        lastQueue = s.queue; lastIndex = s.currentIndex; lastPlaying = s.isPlaying; lastEndless = s.endlessPlay
        evaluate(s)
    }

    private fun evaluate(s: PlaybackState) {
        if (s.endlessPlay != wasOn) {
            wasOn = s.endlessPlay
            gate.reset() // switched on (or off): a miss from before is no reason to wait
        }
        val wanted = EndlessPlay.wanted(s, playable)
        if (wanted == 0) return
        if (!gate.tryStart(clockMs())) {
            if (!gate.busy) scheduleRetry() // waiting out a miss or the spacing: nothing else will wake this up, a request that is running will
            return
        }
        scope.launch { request(s, wanted) }
    }

    private var retry: Job? = null

    /** Looks again when the gate's wait is over. One timer at most; it is not polling, it ends after one look. */
    private fun scheduleRetry() {
        if (retry?.isActive == true) return
        retry = scope.launch {
            wait(gate.waitMs(clockMs()) + 1)
            retry = null
            evaluate(snapshot())
        }
    }

    /**
     * The player stopped because nothing in the queue can be played (the current song's server is gone or unreachable and the phone
     * has no copy). With endless play on, that is the moment to find songs that can: they are added after the stuck one and the first
     * starts, so the music carries on instead of ending in an error. Only called for such a stop, never for a queue that was merely
     * restored or paused, which stays the person's to start.
     */
    fun rescue() {
        val s = snapshot()
        if (!s.endlessPlay || s.queue.isEmpty()) return
        gate.reset() // a miss from before is no reason to wait: the player is stopped and silent now
        if (!gate.tryStart(clockMs())) return
        scope.launch { request(s, EndlessPlay.BATCH, startFirst = true) }
    }

    /** Asks for songs now, without waiting out a miss and without starting any of them: endless play was just switched on over a song that is playing. */
    fun topUp(force: Boolean = false) {
        val s = snapshot()
        if (!s.endlessPlay || s.queue.isEmpty()) return
        gate.reset()
        // [force]: ask for a batch even though enough is queued, because what is queued is about to be replaced.
        val wanted = if (force) EndlessPlay.BATCH else EndlessPlay.wanted(s, playable)
        if (wanted == 0 || !gate.tryStart(clockMs())) return
        scope.launch { request(s, wanted) }
    }

    private suspend fun request(s: PlaybackState, wanted: Int, startFirst: Boolean = false) {
        val basedOn = s.queue.lastOrNull()?.id
        var added = 0
        try {
            var candidates = source.candidates(s.queue)
            var vibe = null as com.musicplus.app.data.curation.VibeContext?
            if (curation != null && candidates.isNotEmpty()) {
                val vibes = curation.vibes(candidates.map { it.track } + s.queue.takeLast(1))
                candidates = candidates.map { it.copy(vibe = vibes[it.track.id]) }
                vibe = curation.context(s.queue, candidates.map { it.track.id })
            }
            val stats = history(candidates.mapTo(HashSet()) { it.track.id })
            // Not what is about to play or just played (the queue), nor what was added lately and may have been taken out on purpose.
            var picks = Suggestions.pick(candidates, s.queue, EndlessPlay.alreadyThere(s) + recent, wanted, playable, stats, wallClockMs(), random, vibe)
            val now = snapshot()
            if (!now.endlessPlay || now.queue.lastOrNull()?.id != basedOn) {
                gate.cancel() // the queue is not the one these were chosen for
                return
            }
            var replayed = false
            if (picks.isEmpty()) {
                // Nothing new: play something again rather than stop. Only the songs about to play and the current one are held back.
                val again = replay(s)
                if (again.isNotEmpty()) {
                    val ahead = s.queue.drop(s.currentIndex.coerceAtLeast(0)).mapTo(HashSet()) { it.id }
                    val againStats = history(again.mapTo(HashSet()) { it.track.id })
                    picks = Suggestions.pick(again, s.queue, ahead, wanted, playable, againStats, wallClockMs(), random)
                    replayed = picks.isNotEmpty()
                }
            }
            if (picks.isNotEmpty()) {
                addToQueue(picks)
                added = picks.size
                if (startFirst) {
                    val index = snapshot().queue.indexOfFirst { it.id == picks.first().id }
                    if (index >= 0) startAt(index)
                }
                picks.forEach { remember(it.id) }
                AppLogger.d(TAG, "endless play ${if (replayed) "replayed" else "added"} ${picks.size}: ${picks.joinToString { it.title }}")
            } else {
                AppLogger.d(TAG, "endless play found nothing to add (${candidates.size} candidate(s))")
            }
        } catch (e: CancellationException) {
            gate.cancel()
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "endless play could not choose songs", e)
        }
        gate.finished(added, clockMs())
        if (added == 0) scheduleRetry() // a miss: the queue has not changed, so only the clock says when to try again
    }

    private fun remember(id: String) {
        recent.addLast(id)
        while (recent.size > REMEMBERED) recent.removeFirst()
    }

    companion object {
        private const val TAG = "EndlessPlayer"
        private const val REMEMBERED = 30

    }
}
