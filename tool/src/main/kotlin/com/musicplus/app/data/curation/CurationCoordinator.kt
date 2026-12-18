package com.musicplus.app.data.curation

import com.musicplus.app.PlaybackState
import com.musicplus.app.Track
import com.musicplus.app.data.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** What endless play asks of the curation: the vibe of songs, and how to weigh them for the next batch. */
interface EndlessCuration {
    suspend fun vibes(tracks: Collection<Track>): Map<String, SongVibe>

    /** The matching context for a batch that follows [queue], choosing among [candidateIds]. */
    suspend fun context(queue: List<Track>, candidateIds: Collection<String>): VibeContext?
}

/**
 * Ties the pure parts to the running app: sets each song's volume as it starts (normalization), keeps the next few songs measured, logs
 * every skip with the inputs it was judged on, and gives endless play the vibe of songs and the context to match them. Created with the
 * playback repository, on its (main) scope; the heavy work is on other dispatchers inside [AnalysisScanner] and [CurationStore].
 *
 * Skips are logged always (that is how the inference is checked against real use) but only change what endless play does when the
 * "Learn from skips" setting is on. That setting is experimental and has no switch in the app's Settings screen: it is off, and only a dev build turns it on.
 */
class CurationCoordinator(
    private val scope: CoroutineScope,
    private val store: CurationStore,
    private val scanner: AnalysisScanner,
    /** The genre of each album id, null where it has none. */
    private val genreOfAlbums: suspend (Collection<String>) -> Map<String, String?>,
    /** When the song's last counted listen was (epoch ms), or null if never. */
    private val lastHeardAt: suspend (String) -> Long?,
    private val normalizeVolume: Flow<Boolean>,
    private val learnFromSkips: Flow<Boolean>,
    private val setVolume: (Float) -> Unit,
    private val addedByEndless: (String) -> Boolean,
    /** The styles the library has songs in, for choosing where a skipping streak moves to. */
    private val availableStyles: suspend () -> List<Family> = { emptyList() },
    /** Whether the person has held endless play to a style: a streak of skips does not override that. */
    private val styleHeld: () -> Boolean = { false },
    /** Endless play should move to this style now (a streak of skips). */
    private val onSwitchStyle: (Family) -> Unit = {},
    /** The streak is over (a song played through, or the person chose something): any move made for it can be forgotten. */
    private val onStreakEnded: () -> Unit = {},
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : EndlessCuration {
    private val mood = SessionMood()
    private val tracker = SkipTracker(clockMs)
    private var drift: Drift? = null

    /** The styles already moved through in this streak of skips, so it keeps moving on rather than going back. */
    private val triedStyles = HashSet<Family>()
    private val streak = SkipSwitch.Streak()

    fun start(state: Flow<PlaybackState>) {
        scope.launch {
            combine(state.map { it.currentTrack }.distinctUntilChanged { a, b -> a?.id == b?.id }, normalizeVolume) { t, on -> t to on }
                .collect { (track, on) -> applyVolume(track, on) }
        }
        // The state arrives with every position tick; the songs to measure only change with the queue or the song, so those ticks are dropped before any list is built.
        scope.launch {
            state.distinctUntilChanged { a, b -> a.queue === b.queue && a.currentIndex == b.currentIndex }
                .map { s -> s.queue.drop(s.currentIndex.coerceAtLeast(0)).take(PREFETCH).map { it.id to it.localFilePath } }
                .distinctUntilChanged().collect { measureAhead(it) }
        }
        scope.launch { state.collect { s -> tracker.observe(s)?.let { onOutcome(it, s) } } }
    }

    /** A new play began (a tap on a song): not a skip, and the drift starts over from wherever the music is now. */
    fun beginPlay() {
        tracker.beginPlay()
        drift = null
        endStreak()
    }

    private suspend fun applyVolume(track: Track?, on: Boolean) {
        if (track == null || !on) { setVolume(1f); return }
        val lufs = store.analysisOf(track.id)?.lufs
        setVolume(VolumeNormalization.volumeFor(lufs))
        if (lufs == null && track.localFilePath != null) {
            // Not measured yet: measure it now and, if it is still the song playing, apply the result.
            if (scanner.ensure(track.id, track.localFilePath)) {
                store.analysisOf(track.id)?.let { setVolumeIfStill(track.id, it.lufs) }
            }
        }
    }

    @Volatile private var currentId: String? = null

    private fun setVolumeIfStill(id: String, lufs: Double) {
        if (currentId == id) setVolume(VolumeNormalization.volumeFor(lufs))
    }

    private suspend fun measureAhead(songs: List<Pair<String, String?>>) {
        currentId = songs.firstOrNull()?.first
        for ((id, path) in songs) if (path != null) scanner.ensure(id, path)
    }

    // ---------------------------------------------------------------- skips

    private suspend fun onOutcome(outcome: SongOutcome, now: PlaybackState) {
        try {
            val idx = now.queue.indexOfFirst { it.id == outcome.trackId }
            if (idx < 0) return
            val song = now.queue[idx]
            val before = now.queue.getOrNull(idx - 1)
            val vibes = vibes(listOfNotNull(before, song))
            val songVibe = vibes[song.id]
            when (outcome) {
                is SongOutcome.Finished -> {
                    mood.onFinished(songVibe)
                    endStreak()
                }
                is SongOutcome.Skipped -> {
                    val beforeVibe = before?.let { vibes[it.id] }
                    val step = if (songVibe?.energy != null && beforeVibe?.energy != null) songVibe.energy - beforeVibe.energy else null
                    val famCost = if (songVibe?.family != null && beforeVibe?.family != null) Vibe.familyCost(beforeVibe.family, songVibe.family) else null
                    val heardAt = lastHeardAt(song.id)
                    val hours = heardAt?.let { (wallClockMs() - it).coerceAtLeast(0L) / 3_600_000.0 }
                    val byEndless = addedByEndless(song.id)
                    val run = mood.nextRun()
                    val reading = SkipInference.read(SkipInference.Skip(outcome.heardMs, outcome.durationMs, step, famCost, hours, run, byEndless))
                    mood.onSkipped(reading)
                    val acted = learnFromSkips.first()
                    store.logSkip(SkipRecord(song.id, wallClockMs(), outcome.heardMs, outcome.durationMs, byEndless, step, famCost, hours, run, reading.weight, reading.songPenalty, reading.moodPenalty, acted))
                    // Quick skips count fully, slower ones half, and a song heard for half a minute starts the count over (see SkipSwitch).
                    if (outcome.heardMs >= SkipSwitch.LISTENED_MS) endStreak()
                    if (streak.onSkip(outcome.heardMs)) switchStyle(songVibe?.family)
                    AppLogger.d(TAG, "skip \"${song.title}\" after ${outcome.heardMs / 1000}s of ${outcome.durationMs / 1000}s: endless=$byEndless step=${step?.let { "%.2f".format(it) }} fam=${famCost?.let { "%.2f".format(it) }} run=$run -> weight ${"%.2f".format(reading.weight)} song ${"%.2f".format(reading.songPenalty)} mood ${"%.2f".format(reading.moodPenalty)} acted=$acted")
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "could not record how a song ended", e)
        }
    }

    private fun endStreak() {
        streak.reset()
        if (triedStyles.isNotEmpty()) {
            triedStyles.clear()
            onStreakEnded()
        }
    }

    /** When the skips in a row add up (see [SkipSwitch.Streak]) endless play moves to the nearest style not yet skipped through. */
    private suspend fun switchStyle(skippedFamily: Family?) {
        if (styleHeld() || skippedFamily == null) return
        val next = SkipSwitch.advance(skippedFamily, triedStyles, availableStyles()) ?: return
        AppLogger.d(TAG, "skips add up, the next skip lands in the new style: endless play moves from $skippedFamily to $next")
        onSwitchStyle(next)
    }

    // ---------------------------------------------------------------- for endless play

    override suspend fun vibes(tracks: Collection<Track>): Map<String, SongVibe> {
        if (tracks.isEmpty()) return emptyMap()
        val genres = genreOfAlbums(tracks.mapNotNull { it.albumId }.toSet())
        val analyses = store.analysisOf(tracks.map { it.id })
        return tracks.associate { it.id to SongVibe.of(it.albumId?.let(genres::get), analyses[it.id]) }
    }

    override suspend fun context(queue: List<Track>, candidateIds: Collection<String>): VibeContext? {
        val last = queue.lastOrNull() ?: return null
        val learn = learnFromSkips.first()
        val lastVibe = vibes(listOf(last))[last.id]
        val start = if (learn && mood.skipMode) mood.anchor ?: lastVibe else lastVibe
        val d = drift ?: Drift(lastVibe?.family?.chain ?: 2.0).also { drift = it }
        val penalties = if (learn) store.songPenalties(candidateIds, wallClockMs()) else emptyMap()
        return VibeContext(start, d, if (learn) mood.stepScale else 1.0, penalties)
    }

    private companion object {
        const val TAG = "Curation"
        const val PREFETCH = 4
    }
}
