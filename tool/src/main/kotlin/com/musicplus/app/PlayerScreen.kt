package com.musicplus.app

import com.musicplus.app.data.LocalAppState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.size
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewModelScope
import com.musicplus.app.data.AppState
import com.musicplus.app.data.AppGraph
import com.musicplus.app.data.DownloadRepository
import com.musicplus.app.data.DownloadStatus
import com.musicplus.app.data.PlaybackRepository
import com.musicplus.app.data.playback.AlbumArtHint
import com.musicplus.app.data.playback.SleepTimerState
import com.musicplus.app.data.playbackRepository
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIconConfiguration
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightProgressBar
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** [inner] drawn in a single [tint], which is what [LightIcon] does to its drawable — used to draw an icon at a lower alpha. */
internal class TintedPainter(private val inner: Painter, private val tint: Color) : Painter() {
    override val intrinsicSize: Size get() = inner.intrinsicSize

    override fun DrawScope.onDraw() {
        with(inner) { draw(size, colorFilter = ColorFilter.tint(tint)) }
    }
}

/**
 * A bar button that looks unavailable while [enabled] is false. [LightBarButton] has no disabled state: a null
 * `onClick` only removes the click, and the icon keeps full contrast, so a button that does nothing reads as broken.
 * A [LightBarButton.Icon] carries its own painter, so the same drawable is drawn faint the way a song that cannot be
 * played is (see [UNAVAILABLE_ALPHA]), with no click and no haptic.
 */
@Composable
private fun seekButton(enabled: Boolean, icon: LightIconConfiguration, description: String, onClick: () -> Unit): LightBarButton {
    if (enabled) return LightBarButton.LightIcon(icon, onClick, contentDescription = description)
    val drawable = painterResource(icon.drawableResource)
    val faint = LightThemeTokens.colors.content.copy(alpha = UNAVAILABLE_ALPHA)
    val painter = remember(drawable, faint) { TintedPainter(drawable, faint) }
    return LightBarButton.Icon(painter, onClick = null, contentDescription = "$description, unavailable while this song streams")
}

/**
 * Which URL actually counts as "the current album art" — shared by
 * [PlayerScreenViewModel] and `AlbumArtScreenViewModel` so both screens agree
 * on exactly the same art for the same playback state, rather than each
 * re-deriving its own answer.
 *
 * Prefers, in order: (1) the explicit hint PlaybackRepository.play() was
 * given — set synchronously by the caller the same moment playback starts,
 * and only for songs of the album it was given for (#77), see [AlbumArtHint];
 * (2) the *album's* art looked
 * up by id, for sessions that didn't supply a hint (e.g. resuming via the
 * mini-player, where nothing is "in progress" to pass one); (3) the track's
 * own art as a last resort. Navidrome assigns every individual track its own
 * distinct coverArt id (a "mf-..." id, separate from the album's "al-..."
 * one) even when it's the exact same embedded image every other track on the
 * album shares, so falling all the way back to (3) without ever reaching (1)
 * or (2) means a real, uncached fetch every time — confirmed on-device
 * 2026-09-18. (1) is what actually avoids the one-frame flash a Room-based
 * lookup can't fully avoid on its own, since it needs an async combine to
 * resolve even when the answer is already known synchronously at
 * play()-time.
 */
fun resolveAlbumArtId(track: Track?, albums: List<Album>, hint: AlbumArtHint?): String? =
    hint?.coverArtIdFor(track) ?: albums.find { it.id == track?.albumId }?.coverArtId ?: track?.coverArtId

/**
 * The art id as the screen shows it, live. Keyed on the current track, not on the whole playback state: that state changes with every
 * playback tick (about four a second), and each change used to run [resolveAlbumArtId]'s scan over every album (2,154 on the phone)
 * for an answer that cannot have changed (issue #56). Both Now Playing and the full-screen art use it.
 */
fun albumArtIdFlow(state: Flow<PlaybackState>, albums: Flow<List<Album>>, hint: Flow<AlbumArtHint?>): Flow<String?> =
    combine(state.map { it.currentTrack }.distinctUntilChanged(), albums, hint) { track, all, h -> resolveAlbumArtId(track, all, h) }

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlayerScreenViewModel(
    private val playback: PlaybackRepository,
    private val libraryRepository: com.musicplus.app.data.LibraryRepository,
    private val syncQueueRepository: com.musicplus.app.data.SyncQueueRepository,
    private val downloadRepository: DownloadRepository,
    appState: AppState,
) : LightViewModel<Unit>() {

    val state: StateFlow<PlaybackState> =
        playback.state.screenState(viewModelScope, playback.currentSnapshot())

    /** Ephemeral, in-memory-only sleep timer — see [com.musicplus.app.data.playback.SleepTimer.state]'s doc. */
    val sleepTimerState: StateFlow<SleepTimerState?> = playback.sleepTimer.state

    // Seeded from the same synchronous values [resolveAlbumArtId] would
    // eventually settle on, not null — every navigation to PlayerScreen (even
    // replaying the identical track) creates a fresh ViewModel, and this
    // StateFlow's initial value otherwise has nothing to do with whether the
    // art was already known a moment ago. Confirmed on-device 2026-09-18:
    // even the *same* track played twice in a row still flashed
    // placeholder-then-art here, purely from this cold start. The album tier
    // comes from the app state's cached albums, the process-lifetime copy of the
    // albums list, so a song that was started without a hint (from a list, a
    // playlist, or restored at launch) has its art on the first frame too;
    // the live albums flow below only confirms it (issue #54).
    val albumArtId: StateFlow<String?> = albumArtIdFlow(
        state, libraryRepository.observeAlbums(), playback.albumArtHint,
    ).screenState(
        viewModelScope,
        resolveAlbumArtId(playback.currentSnapshot().currentTrack, appState.library.albums.value.value, playback.albumArtHint.value),
    )

    /** True while the current track's favorite state is still waiting to reach the server (issue #24) — the star's own filled/outline state already reflects the optimistic local value, so this drives a separate "still syncing" indicator rather than a third icon state. */
    val isFavoritePending: StateFlow<Boolean> = state
        .map { it.currentTrack?.id }
        .distinctUntilChanged()
        .flatMapLatest { trackId -> trackId?.let { syncQueueRepository.isFavoritePending(it) } ?: flowOf(false) }
        .screenState(viewModelScope, false)

    /** The current track's download state, live — drives the download icon (issue #48). */
    val downloadStatus: StateFlow<DownloadStatus?> = state
        .map { it.currentTrack?.id }
        .distinctUntilChanged()
        .flatMapLatest { trackId ->
            trackId?.let { downloadRepository.observeStatus(it).map { entity -> entity?.status } } ?: flowOf(null)
        }
        .screenState(viewModelScope, null)

    /** Same tap as every list's per-track download row: see `DownloadRepository.tap` in DownloadStates.kt. */
    fun toggleDownloadCurrentTrack() {
        val track = state.value.currentTrack ?: return
        val status = downloadStatus.value
        viewModelScope.launch { downloadRepository.tap(track, status) }
    }

    fun togglePlayPause() = playback.playQueue.togglePlayPause()
    fun skipBack() = playback.playQueue.skipBack()
    fun skipForward() = playback.playQueue.skipForward()
    fun skipToPrevious() = playback.playQueue.skipToPrevious()
    fun skipToNext() = playback.playQueue.skipToNext()

    fun toggleFavoriteCurrentTrack() {
        val track = state.value.currentTrack ?: return
        // The queue's own copy of the song follows from there too (see Favorites), so the star here updates whichever screen set it.
        viewModelScope.launch { syncQueueRepository.setTrackFavorite(track.id, !track.isFavorite) }
    }

    fun toggleShuffle() = playback.playQueue.setShuffle(!state.value.shuffle)

    /** Tap on the infinity: endless play on (as Home's button does) and its style menu. With it already on, just the menu; hold turns it off. */
    fun openEndlessMenu(open: () -> Unit) {
        if (state.value.endlessPlay) open() else playback.startEndlessPlayAsync(open)
    }

    fun toggleEndlessPlay() = if (state.value.endlessPlay) playback.playQueue.setEndlessPlay(false) else playback.startEndlessPlayAsync {}

    fun cycleRepeatMode() {
        val next = when (state.value.repeatMode) {
            RepeatMode.OFF -> RepeatMode.REPEAT_QUEUE
            RepeatMode.REPEAT_QUEUE -> RepeatMode.REPEAT_TRACK
            RepeatMode.REPEAT_TRACK -> RepeatMode.OFF
        }
        playback.playQueue.setRepeatMode(next)
    }

}

/**
 * Now-playing screen: current track, transport controls, favorite/shuffle/repeat
 * toggles, and (Issue #4) the upcoming queue with per-row remove and up/down
 * reorder. Reached from HomeScreen's menu, the persistent mini-player
 * (MusicPlusScaffold), or a track/album list that starts playback (see
 * AlbumDetailScreen).
 *
 * `sealedActivity` is captured as a property here (unlike other screens) because
 * `playbackRepository(...)` needs it in `createViewModel()`, and
 * `SimpleLightScreen` doesn't retain the raw activity for subclasses to reuse
 * (only the derived `lightContext` is exposed) — see the SDK reference notes.
 */
class PlayerScreen(private val sealedActivity: SealedLightActivity) :
    LightScreen<Unit, PlayerScreenViewModel>(sealedActivity) {

    override val viewModelClass = PlayerScreenViewModel::class.java

    override fun createViewModel(): PlayerScreenViewModel {
        val graph = AppGraph.from(lightContext)
        val playback = playbackRepository(sealedActivity, lightContext)
        return PlayerScreenViewModel(playback, graph.libraryRepository, graph.syncQueueRepository, graph.downloadRepository, graph.appState)
    }

    @Composable
    override fun Content() {
        val state by viewModel.state.collectAsState()
        val albumArtId by viewModel.albumArtId.collectAsState()
        val isFavoritePending by viewModel.isFavoritePending.collectAsState()
        val downloadStatus by viewModel.downloadStatus.collectAsState()
        val sleepTimerState by viewModel.sleepTimerState.collectAsState()
        val showArtwork by LocalAppState.current.settings.showAlbumArtwork.value.collectAsState()
        val track = state.currentTrack
        val trackActions = rememberTrackActions(sealedActivity, lightContext)
        // Holding the cover or the title opens the song's menu (with "Go to artist" and "Go to album"); tapping the cover still opens it full screen.
        val openSongMenu: () -> Unit = { track?.let { trackActions.openNowPlayingMenu(it) } }
        val upcoming = state.upcomingTracks

        // Self-dismiss rather than show an empty "Nothing playing" screen —
        // there's no legitimate reason to linger here once nothing's queued.
        // PlaybackRepository.clearQueue() now always keeps the currently
        // playing track (reported live: clearing the queue shouldn't stop
        // playback), so this no longer fires from that flow specifically —
        // it's a defensive fallback for the case nothing was ever queued in
        // the first place, kept because reaching this screen with a null
        // track should never show a dead page regardless of how it happens.
        LaunchedEffect(track) {
            if (track == null) goBack()
        }

        // showMiniPlayer = false — the full now-playing UI is already on screen
        // here, a mini-player row would just duplicate it.
        MusicPlusScaffold(
            screen = this,
            topBar = {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = { goBack() }),
                    center = LightTopBarCenter.Text("Now Playing"),
                    rightButton = LightBarButton.LightIcon(
                        icon = LightIcons.LIST,
                        onClick = { navigateTo(::QueueScreen) },
                        contentDescription = "View queue",
                    ),
                )
            },
            showMiniPlayer = false,
            bottomBar = {
                LightBottomBar(
                    items = listOf(
                        LightBarButton.LightIcon(LightIcons.REWIND, viewModel::skipToPrevious, contentDescription = "Previous track"),
                        seekButton(state.canSeek, LightIcons.SKIP_BACKWARD_FIFTEEN, "Back 15s", viewModel::skipBack),
                        // REFRESH during the loading window, turning — see MusicPlusScaffold's identical mini-player
                        // treatment for why this can't just reuse the plain paused-looking PLAY icon here, and
                        // [SpinningPainter] for why a bar button turns by way of its painter.
                        if (state.isLoading) {
                            val spin = rememberSpinDegrees()
                            val icon = painterResource(LightIcons.REFRESH.drawableResource)
                            val tint = LightThemeTokens.colors.content
                            LightBarButton.Icon(
                                remember(icon, tint) { SpinningPainter(icon, tint, spin, fill = 2f / 3f) },
                                viewModel::togglePlayPause,
                                contentDescription = "Loading",
                            )
                        } else {
                            LightBarButton.LightIcon(
                                if (state.isPlaying) LightIcons.PAUSE else LightIcons.PLAY,
                                viewModel::togglePlayPause,
                                contentDescription = if (state.isPlaying) "Pause" else "Play",
                            )
                        },
                        seekButton(state.canSeek, LightIcons.SKIP_FORWARD_FIFTEEN, "Forward 15s", viewModel::skipForward),
                        LightBarButton.LightIcon(LightIcons.FAST_FORWARD, viewModel::skipToNext, contentDescription = "Next track"),
                    ),
                )
            },
        ) {
            // Reported previously, still not addressed until now: with artwork off,
            // AlbumArt below renders nothing (zero height — see its own doc), so
            // without this the title/timeline/controls block just stacked at the
            // top under an empty top bar instead of sitting in the middle of the
            // space the artwork would have occupied. Only added when artwork's off
            // — the weight(1f) spacer below (which pushes "Up Next" toward the
            // bottom) already gives the with-artwork layout its intended shape, and
            // balancing it with an equal spacer here would re-center that case too,
            // which was never reported as wrong.
            if (!showArtwork) {
                Spacer(modifier = Modifier.weight(1f))
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2f.gridUnitsAsDp()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Same size/padding as AlbumDetailScreen's header art — was 13f
                // with its own top-level padding before, which (combined with
                // title/artist/progress/duration/shuffle-row below it) pushed
                // "Up next" off the bottom of the screen entirely on-device,
                // and made the art size visibly jump between these two screens.
                // Confirmed both problems live 2026-09-18.
                //
                // Only tappable when there's real art to show full-screen (issue
                // #37) — AlbumArt itself already renders just the placeholder
                // icon for a null url or the artwork setting being off, and
                // opening AlbumArtScreen onto that would just be a blank/empty
                // full-screen view with nothing to look at.
                AlbumArt(
                    lightContext = lightContext,
                    coverArtId = albumArtId,
                    size = 9f.gridUnitsAsDp(),
                    placeholderIconSize = 4f,
                    modifier = Modifier
                        .let { m ->
                            if (showArtwork && albumArtId != null) {
                                m.lightCombinedClickable(onClick = { navigateTo(::AlbumArtScreen) }, onLongClick = openSongMenu)
                            } else {
                                m.lightCombinedClickable(onClick = {}, onLongClick = openSongMenu)
                            }
                        }
                        .padding(vertical = 1f.gridUnitsAsDp()),
                )
                LightText(
                    text = track?.title ?: "Nothing playing",
                    variant = LightTextVariant.Heading,
                    modifier = Modifier.fillMaxWidth().lightCombinedClickable(onClick = {}, onLongClick = openSongMenu),
                    align = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                LightText(
                    text = track?.artistName.orEmpty(),
                    variant = LightTextVariant.Detail,
                    modifier = Modifier.fillMaxWidth(),
                    align = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                if (state.errorMessage != null) {
                    LightText(
                        text = state.errorMessage.orEmpty(),
                        variant = LightTextVariant.Fine,
                        modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
                    )
                }

                Spacer(modifier = Modifier.height(0.5f.gridUnitsAsDp()))
                // LightProgressBar (sdk/ui/.../LightProgressBar.kt) is two plain
                // Boxes with a background color — no semantics{} block at all, so
                // on its own it's fully decorative to a screen reader (confirmed
                // by reading the SDK source, not assumed). The position/duration
                // text right below it already makes this info available, but only
                // as a fixed text node a screen reader has to separately land on;
                // exposing it directly on the bar itself as real progress semantics
                // (rather than leaving it silent) is the standard, low-risk fix —
                // doesn't touch the SDK component, just what this screen wraps it
                // with. Never checked against a screen reader before this pass
                // (issue #36).
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics {
                            progressBarRangeInfo = ProgressBarRangeInfo(
                                current = state.positionMs.toFloat(),
                                range = 0f..state.durationMs.toFloat().coerceAtLeast(0f),
                            )
                            contentDescription =
                                "Playback position ${formatClock(state.positionMs)} of ${formatClock(state.durationMs)}"
                        },
                ) {
                    LightProgressBar(
                        colors = LightThemeTokens.colors,
                        progress = if (state.durationMs > 0) state.positionMs.toFloat() / state.durationMs else 0f,
                    )
                }
                LightText(
                    text = "${formatClock(state.positionMs)} / ${formatClock(state.durationMs)}",
                    variant = LightTextVariant.Fine,
                )

                // Icon-only, no text labels: shuffle/repeat/favorite/lyrics are all
                // standard, self-explanatory iconography — a visible label next to
                // each one defeats the point of using icons at all.
                // contentDescription still carries the meaning for accessibility.
                // CenterVertically, not the Row default (Top) — ToggleableIcon's
                // circular pill adds its own padding around shuffle/repeat, making
                // those two taller than the plain favorite/lyrics LightIcons next
                // to them; Top-aligned, that extra padding pushed their glyphs
                // down relative to the others instead of sharing a center.
                // Reported live.
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 0.5f.gridUnitsAsDp()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconSlot { ToggleableIcon(
                        icon = LightIcons.SHUFFLE,
                        active = state.shuffle,
                        contentDescription = if (state.shuffle) "Shuffle on" else "Shuffle off",
                        onClick = { viewModel.toggleShuffle() },
                    ) }
                    IconSlot { ToggleableIcon(
                        icon = LightIcons.LOOP,
                        active = state.repeatMode != RepeatMode.OFF,
                        // "1" badge distinguishes REPEAT_TRACK from REPEAT_QUEUE —
                        // both use the same LOOP glyph and active-pill treatment,
                        // and there's no dedicated "repeat one" icon in LightIcons
                        // (confirmed via source) to tell them apart otherwise.
                        badge = if (state.repeatMode == RepeatMode.REPEAT_TRACK) "1" else null,
                        // Was "Repeat ${state.repeatMode.name.lowercase()}" — for
                        // REPEAT_QUEUE/REPEAT_TRACK that read the raw enum constant
                        // with its underscore intact ("Repeat repeat_queue", "Repeat
                        // repeat_track") to a screen reader instead of words. Purely
                        // an accessibility bug — nothing on screen shows this string,
                        // only TalkBack announcing this icon — and was never checked
                        // against a screen reader before this pass (issue #36).
                        contentDescription = when (state.repeatMode) {
                            RepeatMode.OFF -> "Repeat off"
                            RepeatMode.REPEAT_QUEUE -> "Repeat queue"
                            RepeatMode.REPEAT_TRACK -> "Repeat track"
                        },
                        onClick = { viewModel.cycleRepeatMode() },
                    ) }
                    // Endless play: the queue keeps growing with suggested songs. Our own infinity glyph (res/drawable), in the same pill
                    // the other two toggles use. Turning it on turns repeat off, and the reverse.
                    IconSlot { ToggleableIcon(
                        drawableResource = R.drawable.ic_infinity_white,
                        active = state.endlessPlay,
                        contentDescription = if (state.endlessPlay) "Endless play on" else "Endless play off",
                        onClick = { viewModel.openEndlessMenu { navigateTo(::EndlessStartScreen) } },
                        onLongClick = { viewModel.toggleEndlessPlay() },
                    ) }
                    IconSlot { LightIcon(
                        icon = if (track?.isFavorite == true) LightIcons.STAR else LightIcons.STAR_OUTLINE,
                        size = 1.5f,
                        contentDescription = if (track?.isFavorite == true) "Favorited" else "Favorite",
                        modifier = Modifier
                            .lightClickable { viewModel.toggleFavoriteCurrentTrack() },
                    ) }
                    // Opens LyricsScreen (issue #14) — a separate full screen, not
                    // an inline pane here: this screen is already full (art, title,
                    // artist, progress, duration, this icon row, Up Next, transport
                    // controls) and a lyrics pane squeezed into whatever was left
                    // rendered as a couple of clipped pixels on-device, confirmed
                    // live. Only shown once something is actually playing.
                    if (track != null) {
                        IconSlot { LightIcon(
                            icon = LightIcons.AUDIO_MESSAGE,
                            size = 1.5f,
                            contentDescription = "Lyrics",
                            modifier = Modifier
                                .lightClickable { navigateTo(::LyricsScreen) },
                        ) }
                        // Download the playing song (issue #48) — same icon, label
                        // and tap behaviour as every list's per-track download row
                        // (TrackActionItems.kt's downloadStatusIcon/Label).
                        IconSlot { LightIcon(
                            icon = downloadStatusIcon(downloadStatus),
                            size = 1.5f,
                            contentDescription = downloadStatusLabel(downloadStatus),
                            modifier = Modifier
                                .lightClickable { viewModel.toggleDownloadCurrentTrack() },
                        ) }
                    }
                    // Sleep timer — tapping always opens SleepTimerPickerScreen,
                    // whether or not one's currently running: with nothing running it's
                    // a plain picker, and with one active the same screen also offers
                    // "Cancel timer" and lets a new duration replace it. No
                    // ALARM_OFF/outline counterpart exists in this SDK's icon
                    // set (confirmed via LightIcons source, same as LOOP's
                    // missing "repeat one" icon above), so the active/inactive
                    // states reuse ToggleableIcon's pill-background treatment
                    // instead of swapping the glyph itself, same as
                    // shuffle/repeat just above.
                    IconSlot { ToggleableIcon(
                        icon = LightIcons.ALARM,
                        active = sleepTimerState != null,
                        contentDescription = if (sleepTimerState != null) "Sleep timer running" else "Sleep timer",
                        onClick = { navigateTo(::SleepTimerPickerScreen) },
                    ) }
                }

                // The star's own filled/outline state already reflects the tap
                // optimistically — this is the only signal that it hasn't
                // actually reached the server yet (issue #24).
                if (isFavoritePending) {
                    LightText(
                        text = "Favorite syncing…",
                        variant = LightTextVariant.Fine,
                        modifier = Modifier.fillMaxWidth(),
                        align = TextAlign.Center,
                    )
                }
            }

            // Pushes "Up Next" down to sit just above the transport controls
            // rather than immediately under the shuffle/repeat/favorite row —
            // reported live as reading like part of the now-playing track info
            // instead of a lead-in to the controls below it.
            Spacer(modifier = Modifier.weight(1f))

            // "Up Next:" and the next track's name share one row, centered as
            // a pair rather than justified (label hugging the left edge,
            // title hugging the right) — reported live as reading better
            // centered. Small/Fine text, same size as the duration readout
            // above — this is a secondary hint, not on par with the current
            // track's own title. Full queue (reorder/remove, the whole list)
            // lives in QueueScreen, reachable via the queue icon on the top
            // bar (this screen) or the mini-player (every other screen) — no
            // separate "view queue" link needed here since that icon is
            // already always visible. Nothing renders at all when the queue
            // is empty — no placeholder text.
            if (upcoming.isNotEmpty()) {
                val nextTrack = upcoming.first()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .lightClickable { navigateTo(::QueueScreen) }
                        .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(0.5f.gridUnitsAsDp(), Alignment.CenterHorizontally),
                ) {
                    LightText(text = "Up Next:", variant = LightTextVariant.Fine, maxLines = 1)
                    LightText(
                        text = nextTrack.title,
                        variant = LightTextVariant.Fine,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 14f.gridUnitsAsDp()),
                    )
                }
            }
        }
    }
}

/**
 * One icon of Now Playing's toggle row, in an equal share of the row's width and centred in it. The row used to space icons by padding
 * alone, so the larger circle of a toggle and the plainer star, lyrics and download glyphs left uneven gaps and the row looked
 * off-centre (reported live); equal slots make the spacing even whatever each icon's own size.
 */
@Composable
private fun RowScope.IconSlot(content: @Composable () -> Unit) {
    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) { content() }
}

/**
 * A shuffle/repeat-style icon that shows whether it's currently active — the
 * plain glyph alone looked identical whether on or off, which is exactly what
 * was reported live: nothing in Now Playing showed shuffle/repeat's current
 * state at all. [active] draws the glyph inverted on a solid circle (background colour on content colour): the earlier
 * soft tint was nearly unreadable on the black-and-white screen. [badge] (used
 * only for REPEAT_TRACK, to distinguish it from REPEAT_QUEUE) overlays a tiny
 * label in the corner — there's no dedicated "repeat one" icon to reach for
 * instead (confirmed via LightIcons source).
 */
@Composable
private fun ToggleableIcon(
    icon: LightIconConfiguration,
    active: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badge: String? = null,
    onLongClick: (() -> Unit)? = null,
) = ToggleableIcon(icon.drawableResource, active, contentDescription, onClick, modifier, badge, onLongClick)

/**
 * The same toggle from a drawable resource id: [LightIconConfiguration] is sealed inside the SDK, so an icon of our own (endless
 * play's infinity sign) cannot be one, but it can be drawn exactly the way [LightIcon] draws one: the theme's content colour, 1.5 grid units square.
 */
@Composable
private fun ToggleableIcon(
    @DrawableRes drawableResource: Int,
    active: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badge: String? = null,
    onLongClick: (() -> Unit)? = null,
) {
    Box(
        modifier = modifier
            // Active is INVERTED: a solid circle in the content colour with the glyph drawn in the background colour. The old soft
            // 20% tint was nearly invisible on the phone's black and white screen (reported live, 2026-12-08).
            .background(
                if (active) LightThemeTokens.colors.content else Color.Transparent,
                CircleShape,
            )
            .let { if (onLongClick != null) it.lightCombinedClickable(onClick = onClick, onLongClick = onLongClick) else it.lightClickable(onClick = onClick) }
            .padding(0.35f.gridUnitsAsDp()),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(drawableResource),
            contentDescription = contentDescription,
            colorFilter = ColorFilter.tint(if (active) LightThemeTokens.colors.background else LightThemeTokens.colors.content),
            modifier = Modifier
                .size(1.5f.gridUnitsAsDp())
                .semantics { this.contentDescription = contentDescription },
        )
        if (badge != null) {
            // Micro (8sp) was illegible sitting directly on the icon's own
            // strokes — reported live. Superfine (16sp) plus a small solid
            // backing chip, offset outside the circle instead of centered on
            // it, keeps the badge from blending into the glyph underneath it.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 0.3f.gridUnitsAsDp(), y = 0.3f.gridUnitsAsDp())
                    .background(LightThemeTokens.colors.background, CircleShape)
                    .padding(horizontal = 0.15f.gridUnitsAsDp()),
            ) {
                LightText(text = badge, variant = LightTextVariant.Superfine)
            }
        }
    }
}
