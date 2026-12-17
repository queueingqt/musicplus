package com.musicplus.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.musicplus.app.data.curation.Family
import com.musicplus.app.data.curation.label
import com.musicplus.app.data.PlaybackRepository
import com.musicplus.app.data.AppGraph
import com.musicplus.app.data.playbackRepository
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class EndlessStartScreenViewModel(private val playback: PlaybackRepository) : LightViewModel<Unit>() {
    val state: Flow<PlaybackState> = playback.state
    val genre: StateFlow<Family?> = playback.endlessStyle
    fun anyGenre() = playback.clearEndlessStyle()
}

/**
 * Where Home's infinity button lands: music is already playing (the button started it), and this screen says what it started with. The
 * person can keep that song (on to Now Playing) or choose a genre, which restarts from a song of it and keeps endless play to that genre.
 */
class EndlessStartScreen(private val sealedActivity: SealedLightActivity) :
    LightScreen<Unit, EndlessStartScreenViewModel>(sealedActivity) {
    override val viewModelClass = EndlessStartScreenViewModel::class.java
    override fun createViewModel() = EndlessStartScreenViewModel(playbackRepository(sealedActivity, lightContext))

    @Composable
    override fun Content() {
        val state by viewModel.state.collectAsState(initial = PlaybackState())
        val genre by viewModel.genre.collectAsState()
        val track = state.currentTrack

        MusicPlusScaffold(
            screen = this,
            topBar = {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = { goBack() }),
                    center = LightTopBarCenter.Text(""),
                )
            },
            showMiniPlayer = false,
        ) {
            LightScrollView(modifier = Modifier.fillMaxWidth().padding(1f.gridUnitsAsDp())) {
                LightText(text = "Starting with", variant = LightTextVariant.Fine, lighten = true)
                LightText(text = track?.title ?: "…", variant = LightTextVariant.Heading)
                track?.artistName?.let { LightText(text = it, variant = LightTextVariant.Detail, lighten = true) }
                LightText(
                    text = genre?.let { "Only ${it.label}" } ?: "Any genre",
                    variant = LightTextVariant.Fine,
                    lighten = true,
                    modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp(), bottom = 0.5f.gridUnitsAsDp()),
                )
                SelectableRow(label = "Keep this song", selected = false, onClick = { navigateTo(::PlayerScreen) })
                SelectableRow(label = "Choose a genre", selected = false, onClick = { navigateTo(::EndlessGenreScreen) })
                if (genre != null) SelectableRow(label = "Any genre", selected = false, onClick = { viewModel.anyGenre() })
            }
        }
    }
}

class EndlessGenreScreenViewModel(private val playback: PlaybackRepository, private val load: suspend () -> List<Family>) : LightViewModel<Unit>() {
    var genres by mutableStateOf<List<Family>?>(null)
        private set

    init { viewModelScope.launch { genres = load() } }

    fun pick(style: Family, onStarted: () -> Unit) = playback.startEndlessInStyleAsync(style, onStarted)
}

/** A short list of broad styles (never the library's raw genres), biggest first. Picking one plays a song of it now and holds endless play to it; back on the screen before. */
class EndlessGenreScreen(private val sealedActivity: SealedLightActivity) :
    LightScreen<Unit, EndlessGenreScreenViewModel>(sealedActivity) {
    override val viewModelClass = EndlessGenreScreenViewModel::class.java
    override fun createViewModel(): EndlessGenreScreenViewModel {
        val graph = AppGraph.from(lightContext)
        return EndlessGenreScreenViewModel(playbackRepository(sealedActivity, lightContext)) { graph.libraryRepository.styles() }
    }

    @Composable
    override fun Content() {
        val genres = viewModel.genres
        MusicPlusScaffold(
            screen = this,
            topBar = {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = { goBack() }),
                    center = LightTopBarCenter.Text(""),
                )
            },
            showMiniPlayer = false,
        ) {
            LightScrollView(modifier = Modifier.fillMaxWidth().padding(1f.gridUnitsAsDp())) {
                when {
                    genres == null -> Unit
                    genres.isEmpty() -> LightText(text = "No styles in the library", variant = LightTextVariant.Detail, lighten = true)
                    else -> for (g in genres) {
                        SelectableRow(
                            label = g.label,
                            selected = false,
                            onClick = { viewModel.pick(g) { goBack() } },
                        )
                    }
                }
            }
        }
    }
}
