package com.musicplus.app

import com.musicplus.app.data.PhoneMusicHub
import com.musicplus.app.data.TOOL_MANAGER_MUSIC_PATH
import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightEntryPoint
import com.thelightphone.sdk.shared.LightServerData
import com.thelightphone.toolmanager.ClientLeafNode
import com.thelightphone.toolmanager.ClientToolManifest
import com.thelightphone.toolmanager.FileBrowserSpec
import kotlinx.coroutines.flow.StateFlow

/**
 * An entry point is optional (per the SDK reference notes) — only needed for work
 * outside any one screen. Music + doesn't need push notifications, so this mostly
 * exists so `sdk/client/.../LightSdkApplication` has something to call and so
 * there's an obvious home for that work later (e.g. registering server-side push
 * credentials for "download finished" notifications). It does turn on the app
 * switcher preview, below.
 */
@EntryPoint
object MusicPlusEntryPoint : LightEntryPoint {
    override suspend fun onToolCreate(serverData: StateFlow<LightServerData?>) {
        // No-op for now.
    }

    /**
     * What Light's Tool Manager shows for Music +: one folder, "Music +" (`musicplus`, so it is not mistaken for the phone's own Music app), that audio files are dropped into from a computer (mp3, flac,
     * ogg, opus, m4a, aac, wav). Not part of the cloud backup: a music library is too large for it, and the person has the files.
     */
    override fun getToolManagerManifest(): ClientToolManifest = ClientToolManifest(
        title = "Music +",
        roots = listOf(
            ClientLeafNode(
                FileBrowserSpec(
                    label = "Music +",
                    path = TOOL_MANAGER_MUSIC_PATH,
                    headerText = "Drop audio files here (mp3, flac, ogg, opus, m4a, aac, wav). They show up in Music + as Phone Only songs, " +
                        "grouped by their tags, and play with no server.",
                ),
            ),
        ),
    )

    /** Files were added or removed from the dashboard: the songs follow, in the same run. See [com.musicplus.app.data.PhoneMusic.scan]. */
    override suspend fun onToolManagerDataUpdate() {
        PhoneMusicHub.filesChanged()
    }

    // Shows a preview of the app in the app switcher; the SDK leaves this off, which
    // gives a blank card (issue #52). The SDK's own comment says to leave it off
    // unless building for other devices, and that LightOS may briefly show a stale
    // screenshot when it brings the app back to the front.
    // BEFORE SUBMITTING TO LIGHT'S STORE (issue #53): check whether Light accepts this,
    // and if it is a blocker, delete this override.
    override val enableRecentsScreenshots: Boolean
        get() = true
}
