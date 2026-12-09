package com.musicplus.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.musicplus.app.data.AppLogger
import com.musicplus.app.data.PlexAccount
import com.musicplus.app.data.PlexApiException
import com.musicplus.app.data.PlexIdentity
import com.musicplus.app.data.PlexServerChoice
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What linking a Plex account settled: one of its servers, reachable at [baseUrl], with the [token] and [clientId] to use with it. */
data class PlexLinkResult(
    val name: String,
    val baseUrl: String,
    val token: String,
    val clientId: String,
    val machineId: String,
    val addresses: List<String>,
)

/** What the link page is showing. */
sealed interface PlexLinkState {
    /** Asking plex.tv for a code. */
    object Asking : PlexLinkState

    /** Waiting for the person to enter [code] at plex.tv/link. */
    data class Code(val code: String) : PlexLinkState

    /** Finding the account's servers, or one's address. */
    data class Working(val what: String) : PlexLinkState

    /** The account has several servers: one to pick. */
    data class Choose(val servers: List<PlexServerChoice>) : PlexLinkState

    /** Nothing more will happen without a retry. */
    data class Stopped(val message: String) : PlexLinkState
}

/**
 * Signing in to Plex the way its TV apps do (see [PlexAccount]): the screen shows a short code, the person types it at plex.tv/link
 * on any other device, and the account's servers are listed. Neither a password nor an address is typed on the phone.
 *
 * The progress is held here rather than in the composition, which the SDK disposes while another page is on top.
 */
class PlexLinkScreenViewModel(
    private val newAccount: (clientId: String) -> PlexAccount = { PlexAccount(it) },
) : LightViewModel<PlexLinkResult>() {

    private val _state = MutableStateFlow<PlexLinkState>(PlexLinkState.Asking)
    val state: StateFlow<PlexLinkState> = _state.asStateFlow()

    /** One identity for the whole link: the code is asked for under it, the token is issued to it, and the saved server keeps it. */
    private val clientId = PlexIdentity.newClientId()
    private var account: PlexAccount? = null
    private var token: String? = null
    private var linking: Job? = null
    private var finish: ((PlexLinkResult) -> Unit)? = null

    override fun onScreenShow(screen: SimpleLightScreen<PlexLinkResult>) {
        finish = { screen.goBack(it) }
        if (linking == null) start()
    }

    fun start() {
        linking?.cancel()
        linking = viewModelScope.launch {
            val plex = account ?: newAccount(clientId).also { account = it }
            _state.value = PlexLinkState.Asking
            val pin = plex.requestPin().getOrElse {
                AppLogger.e("PlexLink", "asking plex.tv for a code failed: ${it::class.simpleName}: ${it.message}")
                return@launch stopped("Couldn't reach plex.tv. Check the connection and try again.")
            }
            _state.value = PlexLinkState.Code(pin.code)
            val granted = plex.awaitToken(pin) ?: return@launch stopped("The code wasn't entered in time.")
            token = granted
            _state.value = PlexLinkState.Working("Finding your servers")
            val servers = plex.servers(granted).getOrElse {
                AppLogger.e("PlexLink", "listing the account's servers failed: ${it::class.simpleName}: ${it.message}")
                return@launch stopped(if (it is PlexApiException && it.code == 401) "Plex didn't accept the sign-in." else "Couldn't list your servers.")
            }
            when (servers.size) {
                0 -> stopped("No Plex Media Server is on this account.")
                1 -> choose(servers.single())
                else -> _state.value = PlexLinkState.Choose(servers)
            }
        }
    }

    fun choose(server: PlexServerChoice) {
        val plex = account ?: return
        linking?.cancel()
        linking = viewModelScope.launch {
            _state.value = PlexLinkState.Working("Connecting to ${server.name}")
            val reached = plex.firstReachable(server) ?: return@launch stopped("Couldn't reach ${server.name}. Is it switched on, with remote access allowed if you're away from home?")
            finish?.invoke(PlexLinkResult(server.name, reached, server.token, clientId, server.machineId, server.addresses))
        }
    }

    private fun stopped(message: String) {
        _state.value = PlexLinkState.Stopped(message)
    }

    override fun onCleared() {
        account?.close()
        super.onCleared()
    }
}

class PlexLinkScreen(activity: SealedLightActivity) : LightScreen<PlexLinkResult, PlexLinkScreenViewModel>(activity) {

    override val viewModelClass = PlexLinkScreenViewModel::class.java

    override fun createViewModel() = PlexLinkScreenViewModel()

    @Composable
    override fun Content() {
        val state by viewModel.state.collectAsState()
        MusicPlusScaffold(
            screen = this,
            topBar = {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = { goBack() }),
                    center = LightTopBarCenter.Text("Link Plex"),
                )
            },
        ) {
            LightScrollView(modifier = Modifier.fillMaxWidth().padding(1f.gridUnitsAsDp())) {
                when (val s = state) {
                    PlexLinkState.Asking -> Line("Asking Plex for a code…")
                    is PlexLinkState.Code -> {
                        Line("On any other device, go to")
                        LightText(text = "plex.tv/link", variant = LightTextVariant.Copy, modifier = Modifier.padding(vertical = 0.5f.gridUnitsAsDp()))
                        Line("and enter this code:")
                        LightText(text = s.code, variant = LightTextVariant.Heading, modifier = Modifier.padding(vertical = 1f.gridUnitsAsDp()))
                        Line("Waiting for you to enter it…", fine = true)
                    }
                    is PlexLinkState.Working -> Line(s.what + "…")
                    is PlexLinkState.Choose -> {
                        Line("Pick a server")
                        for (server in s.servers) {
                            LightText(
                                text = if (server.owned) server.name else server.name + " (shared)",
                                variant = LightTextVariant.Copy,
                                modifier = Modifier.fillMaxWidth().lightClickable { viewModel.choose(server) }.padding(vertical = 1f.gridUnitsAsDp()),
                            )
                        }
                    }
                    is PlexLinkState.Stopped -> {
                        Line(s.message)
                        LightText(
                            text = "Try again",
                            variant = LightTextVariant.Copy,
                            modifier = Modifier.fillMaxWidth().lightClickable { viewModel.start() }.padding(vertical = 1f.gridUnitsAsDp()),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun Line(text: String, fine: Boolean = false) {
        LightText(
            text = text,
            variant = if (fine) LightTextVariant.Fine else LightTextVariant.Copy,
            modifier = Modifier.fillMaxWidth().padding(bottom = 0.5f.gridUnitsAsDp()),
        )
    }
}
