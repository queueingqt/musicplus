package com.musicplus.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.musicplus.app.data.AppGraph
import com.musicplus.app.data.PlaybackRepository
import com.musicplus.app.data.curation.Family
import com.musicplus.app.data.curation.label
import com.musicplus.app.data.playbackRepository
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class EndlessStartScreenViewModel(private val playback: PlaybackRepository, private val load: suspend () -> List<Family>) : LightViewModel<Unit>() {
    val style: StateFlow<Family?> = playback.endlessStyle

    var styles by mutableStateOf<List<Family>?>(null)
        private set

    init { viewModelScope.launch { styles = load() } }

    fun pick(style: Family) = playback.startEndlessInStyleAsync(style) {}
    fun anyStyle() = playback.clearEndlessStyle()
}

/**
 * Where Home's infinity button lands: music is already playing (the button started it). One short list of broad styles, no further menus;
 * the mini-player shows what is playing, and tapping it opens Now Playing, which is how the song is accepted. Picking a style plays a song of
 * it now and holds endless play to that style; "Any genre" lifts the hold and leaves the song playing.
 */
class EndlessStartScreen(private val sealedActivity: SealedLightActivity) :
    LightScreen<Unit, EndlessStartScreenViewModel>(sealedActivity) {
    override val viewModelClass = EndlessStartScreenViewModel::class.java
    override fun createViewModel(): EndlessStartScreenViewModel {
        val graph = AppGraph.from(lightContext)
        return EndlessStartScreenViewModel(playbackRepository(sealedActivity, lightContext)) { graph.libraryRepository.styles() }
    }

    @Composable
    override fun Content() {
        val style by viewModel.style.collectAsState()
        val styles = viewModel.styles
        MusicPlusScaffold(
            screen = this,
            topBar = {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = { goBack() }),
                    center = LightTopBarCenter.Text(""),
                )
            },
        ) {
            LightScrollView(modifier = Modifier.fillMaxWidth().padding(1f.gridUnitsAsDp())) {
                if (styles != null) {
                    SelectableRow(label = "Any genre", selected = style == null, onClick = { viewModel.anyStyle() })
                    for (f in styles) SelectableRow(label = f.label, selected = style == f, onClick = { viewModel.pick(f) })
                }
            }
        }
    }
}
