package com.musicplus.app.data

import com.musicplus.app.data.curation.Family
import com.musicplus.app.data.curation.SkipSwitch
import com.musicplus.app.data.curation.label
import com.musicplus.app.NoteModal
import com.musicplus.app.PlaybackState
import com.musicplus.app.RepeatMode
import com.musicplus.app.Track
import com.musicplus.app.data.playback.AlbumArtHint
import com.musicplus.app.data.playback.EndlessPlayer
import com.musicplus.app.data.playback.HistorySink
import com.musicplus.app.data.playback.PlayStat
import com.musicplus.app.data.playback.SuggestionTier
import com.musicplus.app.data.playback.Candidate
import com.musicplus.app.data.playback.combinedSource
import com.musicplus.app.data.playback.PlayReportSink
import com.musicplus.app.data.playback.LightQueuePlayer
import com.musicplus.app.data.playback.ListenReporting
import com.musicplus.app.data.playback.PlayQueue
import com.musicplus.app.data.playback.PlayerErrorHandler
import com.musicplus.app.data.playback.PlaybackPersistence
import com.musicplus.app.data.playback.ScrobbleSink
import com.musicplus.app.data.playback.SleepTimer
import com.musicplus.app.data.playback.StreamCache
import com.musicplus.app.data.playback.TrackEnd
import com.musicplus.app.data.playback.TrackEndAction
import com.musicplus.app.data.playback.TrackSources
import com.musicplus.app.data.playback.loadFailureReason
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioErrorKind
import com.thelightphone.sdk.audio.LightAudioPlayback
import com.thelightphone.sdk.audio.LightPlayerSpec
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How many of the most listened-to songs endless play considers, and how many ids one history lookup asks for (SQLite allows 999 variables). */
private const val MOST_PLAYED_CANDIDATES = 30
private const val HISTORY_LOOKUP_CHUNK = 500

/** How long endless play waits for the server's own suggestions before it goes on with the library's alone. */
private const val SERVER_SUGGESTIONS_WAIT_MS = 3_000L

/** How many downloaded songs endless play may replay from when nothing new can be found. */
private const val REPLAY_DOWNLOADS = 60

/** How long a switch of style waits for the first song of the new style before it gives up replacing the queued ones. */
private const val NEW_STYLE_WAIT_MS = 20_000L

/**
 * What screens talk to for playback, and where the playback behaviours are wired to the queue: [PlayQueue] owns the queue and the one
 * SDK player behind it (so nothing here touches the player), and each behaviour is its own module in `data/playback`: listens
 * ([ListenReporting]), the end of a song ([TrackEnd]), the sleep timer ([SleepTimer]), recovery from a player error
 * ([ErrorRecovery]) and saving across a restart ([PlaybackPersistence]).
 *
 * Built around `LightAudioPlayback.Detached`: per the SDK reference notes, that is what survives navigating away from PlayerScreen or
 * the phone locking, and only one detached handle may exist at a time, so this MUST be a single shared instance (see
 * [PlaybackRepositoryHolder]), never constructed fresh per screen.
 */
class PlaybackRepository(
    audio: LightAudio,
    private val apiHolder: ApiLookup,
    private val onServerUnreachable: (serverId: String) -> Unit,
    streamCache: StreamCache,
    private val libraryRepository: LibraryRepository,
    queueDao: QueueDao,
    playbackStateRepository: PlaybackStateRepository,
    private val appSettingsRepository: AppSettingsRepository,
    /** The connection type, for fetching and for the quality to ask for, and the one that orders and paces every fetch. */
    private val gate: FetchGate,
    /** What has been listened to, and when: recorded as listens count, read by endless play. */
    private val playHistoryDao: PlayHistoryDao,
    private val albumDao: AlbumDao,
    private val curationStore: com.musicplus.app.data.curation.CurationStore,
    private val analysisScanner: com.musicplus.app.data.curation.AnalysisScanner,
) {
    // Process-lifetime, same reasoning as AppGraph's own appScope: this repository is itself a process-lifetime singleton (see
    // PlaybackRepositoryHolder), so nothing here needs a narrower scope tied to any particular screen's composition.
    //
    // Main, not Default: every path through this scope eventually calls the player (pause/play/setMediaQueue/seekTo), which wraps a
    // media3 MediaController; those methods throw IllegalStateException off the thread that created the controller (main). Confirmed
    // on-device, 2026-09-17: a launch crashed on exactly this ("MediaController method is called from a wrong thread") the first
    // time anything ran on this scope with Dispatchers.Default. Suspend calls that do real network I/O stay non-blocking regardless:
    // Ktor's CIO engine dispatches its own socket I/O internally rather than blocking the caller's dispatcher.
    //
    // The exception handler is the last line of defence: a failure that reaches it (a song that could not be fetched, say) is logged
    // and shown as an error line instead of taking the whole app down. Before it existed, an uncaught download timeout in a coroutine
    // on this scope crashed the app 8 times in one evening (2026-09-19).
    private val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e ->
                AppLogger.e("PlaybackRepository", "uncaught in a playback coroutine", e)
                playQueue.noteFailure("Couldn't load audio: ${loadFailureReason(e)}")
            },
    )

    /** Decides, for every song the player is given, whether it plays from a file or streams, and whether it can seek (#59). */
    private val sources: TrackSources = TrackSources(
        cache = streamCache,
        apiFor = { apiHolder.forId(it.id) },
        serverUsable = { TrackAvailability.serverUsable(it) },
        priorityOf = { playQueue.priorityForSong(it) },
        streamKbps = { currentStreamMaxBitRateKbps() },
        onWifi = { gate.isWifi() },
    )

    // The queue and the player under one owner (#62).
    private val playQueue: PlayQueue = PlayQueue(
        player = LightQueuePlayer(audio.newPlayer(LightPlayerSpec(playback = LightAudioPlayback.Detached))),
        sources = sources,
        scope = scope,
        isPlayable = { TrackAvailability.isPlayable(it) },
        notify = { NoteModal.show(it) },
        onNewPlay = { listens.beginPlay(); curation.beginPlay() },
        checkpoint = { scope.launch { persistScalarStateIfLoaded() } },
    )

    val state: Flow<PlaybackState> = playQueue.state

    /** The album-art hint of the current play, if any: applies only to songs of the album it was given for. */
    val albumArtHint: StateFlow<AlbumArtHint?> = playQueue.albumArtHint

    /** The state, read synchronously: seeds a fresh screen's `stateIn` so Now Playing does not flash to empty on every navigation. */
    fun currentSnapshot(): PlaybackState = playQueue.snapshot()

    // The sleep timer, and the "the song is about to end" decision that both it (its end-of-song mode) and repeat mode act on.
    val sleepTimer = SleepTimer(scope, onSleep = { pauseForSleepTimer() })
    private val trackEnd = TrackEnd()
    private val trackEndWatcher = scope.launch {
        state.collect { s ->
            when (trackEnd.observe(s, s.repeatMode, sleepTimer.endOfTrackArmed)) {
                TrackEndAction.RESTART_TRACK -> playQueue.restartTrack()
                TrackEndAction.WRAP_QUEUE -> playQueue.wrapToStart()
                TrackEndAction.SLEEP -> sleepTimer.fire()
                null -> {}
            }
        }
    }

    // Per-song volume, measured energy and the skip log (see data/curation). Needs the queue's state and, for the skip log, to ask endless
    // play which songs it added; that is why the lambda reaches for [endlessPlayer], declared below.
    private val curation: com.musicplus.app.data.curation.CurationCoordinator = com.musicplus.app.data.curation.CurationCoordinator(
        scope = scope,
        store = curationStore,
        scanner = analysisScanner,
        genreOfAlbums = { ids -> ids.chunked(HISTORY_LOOKUP_CHUNK).flatMap { albumDao.genreById(it) }.associate { it.id to it.genre } },
        lastHeardAt = { id -> playHistoryDao.getByIds(listOf(id)).firstOrNull()?.lastPlayedAt },
        normalizeVolume = appSettingsRepository.normalizeVolume,
        learnFromSkips = appSettingsRepository.learnFromSkips,
        setVolume = { playQueue.setVolume(it) },
        addedByEndless = { endlessPlayer.addedByEndless(it) },
        availableStyles = { libraryRepository.styles() },
        styleHeld = { endlessGenreFlow.value != null },
        onSwitchStyle = { switchStyleAfterSkips(it) },
        onStreakEnded = { skipStyleFlow.value = null },
    ).also { it.start(state) }

    /** The style endless play is held to (the Endless play screen's "Choose a genre"), or null for any. Forgotten when endless play goes off. */
    private val endlessGenreFlow = MutableStateFlow<Family?>(null)

    /** A style endless play moved to because the person kept skipping (see [SkipSwitch]); not shown as a choice, forgotten when the streak ends. */
    private val skipStyleFlow = MutableStateFlow<Family?>(null)

    /** While a switch of style is settling (see [switchStyleAfterSkips]) a further one waits; a stuck one expires on its own. Monotonic ms. */
    private var styleSwitchBusyUntilMs = 0L
    val endlessStyle: StateFlow<Family?> = endlessGenreFlow
    private val endlessGenreWatcher = scope.launch { state.map { it.endlessPlay }.distinctUntilChanged().collect { if (!it) { endlessGenreFlow.value = null; skipStyleFlow.value = null } } }

    // Endless play: tops the queue up from the library as it runs low. When to, which songs and how to add them are EndlessPlayer's.
    private val endlessPlayer: EndlessPlayer = EndlessPlayer(
        scope = scope,
        history = { ids -> ids.chunked(HISTORY_LOOKUP_CHUNK).flatMap { playHistoryDao.getByIds(it) }.associate { it.songId to PlayStat(it.playCount, it.lastPlayedAt) } },
        source = combinedSource(
            local = { queue -> (endlessGenreFlow.value ?: skipStyleFlow.value)?.let { libraryRepository.styleCandidates(it) } ?: (libraryRepository.endlessCandidates(queue) + mostPlayedCandidates(queue)) },
            remote = { queue -> if (endlessGenreFlow.value != null || skipStyleFlow.value != null) emptyList() else libraryRepository.serverEndlessCandidates(queue) },
            remoteWaitMs = SERVER_SUGGESTIONS_WAIT_MS,
        ),
        playable = { TrackAvailability.isPlayable(it) },
        snapshot = { playQueue.snapshot() },
        addToQueue = { playQueue.addToQueue(it) },
        startAt = { playQueue.jumpToAsync(it) },
        curation = curation,
        replay = { s -> libraryRepository.downloadedCandidates(REPLAY_DOWNLOADS) + s.queue.take(s.currentIndex.coerceAtLeast(0)).map { Candidate(it, SuggestionTier.LOCAL) } },
    ).also { it.start(state) }

    /** The songs of the queue's server that have been listened to most, from the history: what the library's random sample would only hit by luck. */
    private suspend fun mostPlayedCandidates(queue: List<Track>): List<Candidate> {
        val serverId = queue.lastOrNull()?.id?.let(ServerScope::serverOf) ?: return emptyList()
        val ids = playHistoryDao.mostPlayed(serverId, MOST_PLAYED_CANDIDATES)
        if (ids.isEmpty()) return emptyList()
        return libraryRepository.getTracksByIds(ids).map { Candidate(it, SuggestionTier.LOCAL) }
    }

    /** The sleep timer's only effect: pause, and only if actually playing, so a timer firing after a manual pause stays paused. */
    private fun pauseForSleepTimer() {
        playQueue.pauseIfPlaying()
    }

    // Reports listening (scrobbles, a Jellyfin server's play history). What counts as a listen is ListenTracker's business and where it
    // is reported is the sinks': see data/playback.
    private val listens: ListenReporting = ListenReporting(
        scope = scope,
        sinks = listOf(
            ScrobbleSink(apiHolder, { libraryRepository.sameSongElsewhere(it) }, enabled = { appSettingsRepository.scrobblingEnabled.first() }),
            PlayReportSink(apiHolder),
            HistorySink(playHistoryDao),
        ),
    ).also { it.start(state) }

    // Player errors (issues #47/#50): what to retry and what to skip is ErrorRecovery's policy, where to go is Advance's, and carrying it
    // out is PlayerErrorHandler's.
    private val playerErrors = PlayerErrorHandler(
        scope = scope,
        queue = playQueue,
        isPlayable = { TrackAvailability.isPlayable(it) },
        onServerUnreachable = onServerUnreachable,
        notify = { NoteModal.show(it) },
        onNothingPlayable = { endlessPlayer.rescue() },
    ).also { it.start() }

    // Saving and restoring the queue and playback state across a restart is PlaybackPersistence's; this only applies what it restored.
    // Restore must finish before the queue writer starts (see its doc), and both run in this one coroutine, in that order.
    private val persistence = PlaybackPersistence(queueDao, playbackStateRepository) { libraryRepository.getTracksByIds(it) }

    init {
        scope.launch {
            try {
                persistence.restore(stillWanted = { !playQueue.hasStartedRealPlay })?.let { playQueue.restore(it) }
            } finally {
                playQueue.restoreFinished()
            }
            persistence.keepQueueSaved(playQueue.queue)
        }
    }

    private val statePersistenceWatcher = persistence.savePeriodically(scope) { playQueue.saveable() }

    private suspend fun persistScalarStateIfLoaded() {
        playQueue.saveable()?.let { persistence.save(it) }
    }

    // ---- what screens call ----

    /** See [PlayQueue.play]. */
    suspend fun play(tracks: List<Track>, requestedIndex: Int, albumArtId: String? = null) = playQueue.play(tracks, requestedIndex, albumArtId)

    /** See [PlayQueue.playAsync]: what screens call, never their own scope. */
    fun playAsync(tracks: List<Track>, startIndex: Int, albumArtId: String? = null) = playQueue.playAsync(tracks, startIndex, albumArtId)

    suspend fun addToQueue(tracks: List<Track>) = playQueue.addToQueue(tracks)
    fun addToQueueAsync(tracks: List<Track>, onDone: () -> Unit = {}) = playQueue.addToQueueAsync(tracks, onDone)

    /** Anything that inspects the queue on behalf of the person has to wait for this, or right after launch it sees an empty queue. */
    suspend fun awaitQueueRestored() = playQueue.awaitQueueRestored()

    fun clearQueue() = playQueue.clear()
    fun removeFromQueue(index: Int) = playQueue.removeAt(index)

    /** See [PlayQueue.removePlaying]. */
    fun removePlayingFromQueue() = playQueue.removePlaying()
    fun removeServerFromQueue(serverId: String) = playQueue.removeServer(serverId)
    fun moveQueueItem(index: Int, delta: Int) = playQueue.move(index, delta)
    fun updateTrackFavorite(trackId: String, isFavorite: Boolean) = playQueue.updateFavorite(trackId, isFavorite)

    fun togglePlayPause() = playQueue.togglePlayPause()
    fun skipBack() = playQueue.skipBack()
    fun skipForward() = playQueue.skipForward()
    fun skipToNext() = playQueue.skipToNext()
    fun skipToPrevious() = playQueue.skipToPrevious()
    fun seekTo(ms: Long) = playQueue.seekTo(ms)
    suspend fun jumpTo(index: Int) = playQueue.jumpTo(index)
    fun jumpToAsync(index: Int) = playQueue.jumpToAsync(index)
    fun setShuffle(enabled: Boolean) = playQueue.setShuffle(enabled)
    fun setRepeatMode(mode: RepeatMode) = playQueue.setRepeatMode(mode)
    fun setEndlessPlay(enabled: Boolean) = playQueue.setEndlessPlay(enabled)

    /**
     * Pressing endless play, from Home or from Now Playing (turning it on):
     *  - **something is playing**: it plays on, the songs queued after it are dropped, and endless play picks what follows from that song;
     *  - **nothing is playing** (empty, paused, or restored and not started): the queue is cleared and a song is picked and started: a song
     *    of the style when one is chosen, else a favorite or any song of the servers shown.
     * [onStarted] runs once there is a song for Now Playing to show (it would dismiss itself on an empty queue). With nothing to start from the
     * person is told, and endless play is left as it was.
     */
    fun startEndlessPlayAsync(onStarted: () -> Unit) {
        scope.launch {
            playQueue.awaitQueueRestored()
            val now = playQueue.snapshot()
            if (now.queue.isNotEmpty() && now.isPlaying) {
                playQueue.setEndlessPlay(true)
                for (i in now.queue.lastIndex downTo now.currentIndex + 1) playQueue.removeAt(i)
                endlessPlayer.topUp()
            } else {
                val style = endlessGenreFlow.value
                val seeds = if (style != null) libraryRepository.endlessSeedsIn(style) else libraryRepository.endlessSeeds()
                val seed = seeds.firstOrNull { TrackAvailability.isPlayable(it) }
                if (seed == null) {
                    NoteModal.show("Nothing to start from: the library is empty or its servers can't be reached")
                    return@launch
                }
                playQueue.setEndlessPlay(true)
                playQueue.playAsync(listOf(seed), 0) // replaces the queue
            }
            onStarted()
        }
    }

    /**
     * A streak of skips: endless play now chooses from [style]. The songs already queued after the playing one are of the style being
     * skipped, so they go, but only once the first song of the new style is in the queue: an empty queue while the new songs are chosen
     * and fetched left a skip pressed meanwhile with nothing to go to (it stalled on the phone).
     */
    private fun switchStyleAfterSkips(style: Family) {
        val now = playQueue.snapshot()
        if (!now.endlessPlay || now.queue.isEmpty()) return
        // One switch at a time: a person skipping fast set off four in 24 s on the phone, each rebuilding the queue under the one before.
        val nowMs = System.nanoTime() / 1_000_000L
        if (nowMs < styleSwitchBusyUntilMs) return
        styleSwitchBusyUntilMs = nowMs + NEW_STYLE_WAIT_MS + 5_000L
        skipStyleFlow.value = style
        val old = now.queue.drop(now.currentIndex + 1).mapTo(HashSet()) { it.id }
        endlessPlayer.topUp(force = true)
        scope.launch {
            val arrived = withTimeoutOrNull(NEW_STYLE_WAIT_MS) {
                state.first { s -> s.currentIndex >= 0 && s.queue.drop(s.currentIndex + 1).any { it.id !in old } }
            }
            if (arrived != null) playQueue.removeUpcomingWhenSettled(which = { it.id in old }, then = { styleSwitchBusyUntilMs = 0L })
            else styleSwitchBusyUntilMs = 0L
        }
    }

    /** Back to any genre (null) without touching what is playing: the songs endless play adds from here on are chosen as before. */
    fun clearEndlessStyle() { endlessGenreFlow.value = null }

    /**
     * Endless play held to [style]: starts a song of it at once (the queue is replaced, as starting anything new does) and from then on endless
     * play adds only songs of that style. [onStarted] runs once the song is going. With no playable song in the genre the person is told and
     * nothing changes.
     */
    fun startEndlessInStyleAsync(style: Family, onStarted: () -> Unit) {
        scope.launch {
            playQueue.awaitQueueRestored()
            val seed = libraryRepository.endlessSeedsIn(style).firstOrNull { TrackAvailability.isPlayable(it) }
            if (seed == null) {
                NoteModal.show("No ${style.label} song can be played right now")
                return@launch
            }
            endlessGenreFlow.value = style
            playQueue.setEndlessPlay(true)
            playQueue.playAsync(listOf(seed), 0)
            onStarted()
        }
    }

    /** How urgently [songId] is wanted right now, for [FetchGate]: see [PlayQueue.priorityForSong]. */
    fun priorityForSong(songId: String) = playQueue.priorityForSong(songId)

    fun release() = playQueue.release()

    /**
     * Resets every in-memory playback field to empty, used by LocalDataRepository.clearAll() once it has wiped the persisted queue,
     * cached audio and cached art out from under whatever this repository still has loaded. Stops playback first (see
     * [PlayQueue.reset], which also supersedes anything still being handed to the player).
     */
    fun resetInMemoryState() {
        playQueue.reset()
        sleepTimer.cancel()
    }

    /**
     * Picks Wi-Fi or cellular quality based on the connection actually in use right now: read fresh on every call (not cached or
     * observed), same reasoning as reading [apiHolder] fresh each time, since it only needs the answer at the exact moment a song is
     * about to be fetched. [FetchGate.isWifi] reads the connection status, which needs ACCESS_NETWORK_STATE, already granted.
     *
     * Songs are asked for at this cap rather than always as the original file (issue #7: a huge lossless source turned "just the
     * starting song" back into a multi-second block).
     */
    private suspend fun currentStreamMaxBitRateKbps(): Int? =
        if (gate.isWifi()) {
            appSettingsRepository.streamQualityWifi.first()
        } else {
            appSettingsRepository.streamQualityCellular.first()
        }
}

/**
 * Holds the single shared [PlaybackRepository] for the tool's lifetime.
 * `DefaultLightAudio` needs a `SealedLightActivity`, which only a Screen has —
 * whichever screen first triggers playback supplies it; later screens just call
 * [get] again and receive the same instance (they should already have an
 * activity reference too by construction, but it's ignored once created).
 */
object PlaybackRepositoryHolder {
    private val created = kotlinx.coroutines.flow.MutableStateFlow<PlaybackRepository?>(null)
    private var instance: PlaybackRepository?
        get() = created.value
        set(value) { created.value = value }

    /**
     * The repository once something has created it, for a screen that must appear when it does (the mini-player, which is drawn from a
     * queue restored at launch). Never creates it, like [peek].
     */
    val current: kotlinx.coroutines.flow.StateFlow<PlaybackRepository?> get() = created

    /** [graph]: the whole composition root rather than threading each of the repositories/DAOs this needs individually through every call site — see AppGraph.Graph. */
    fun get(
        sealedActivity: com.thelightphone.sdk.SealedLightActivity,
        graph: AppGraph.Graph,
    ): PlaybackRepository =
        instance ?: synchronized(this) {
            instance ?: PlaybackRepository(
                audio = com.thelightphone.sdk.audio.DefaultLightAudio(sealedActivity),
                apiHolder = graph.apiHolder,
                onServerUnreachable = { graph.apiHolder.reachability?.report(it, false) },
                streamCache = graph.streamCache,
                libraryRepository = graph.libraryRepository,
                queueDao = graph.database.queueDao(),
                playbackStateRepository = graph.playbackStateRepository,
                appSettingsRepository = graph.appSettingsRepository,
                gate = graph.fetchGate,
                playHistoryDao = graph.playHistoryDao,
                albumDao = graph.database.albumDao(),
                curationStore = graph.curationStore,
                analysisScanner = graph.analysisScanner,
            ).also { instance = it }
        }

    /**
     * Non-creating lookup — for screens (Home) that want to show "now playing" state
     * if it exists, without themselves spending the app's one detached-audio handle
     * by creating a player before anything has actually been asked to play.
     */
    fun peek(): PlaybackRepository? = instance

    /**
     * Creates the repository at launch when a queue was saved, so the mini-player shows it (issue #55). Creating one used to wait for
     * a play, so a restored queue stayed invisible until something happened to build the repository. Does nothing without a saved
     * queue, so nobody who has never played anything gets a player they did not ask for.
     */
    suspend fun createIfAQueueIsSaved(sealedActivity: com.thelightphone.sdk.SealedLightActivity, graph: AppGraph.Graph) {
        if (instance == null && graph.database.queueDao().count() > 0) get(sealedActivity, graph)
    }
}

/**
 * `AppGraph.from(lightContext)` + [PlaybackRepositoryHolder.get] collapsed to
 * one call — the same 3-line sequence was hand-copied at every call site that
 * needs playback (album/artist/songs/playlist/favorites/search lists). Not an
 * extension on `LightScreen` itself: `SimpleLightScreen.lightContext` is
 * `protected`, invisible to a top-level extension function (confirmed by the
 * compiler, not assumed), so both it and [activity] — itself `internal` to
 * `:sdk:client`, which is exactly why every screen already retains its own
 * `SealedLightActivity` constructor property — stay explicit parameters here.
 */
fun playbackRepository(activity: SealedLightActivity, lightContext: SealedLightContext): PlaybackRepository =
    PlaybackRepositoryHolder.get(activity, AppGraph.from(lightContext))
