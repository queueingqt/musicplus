package com.musicplus.app.data

/**
 * See [WarmedFlow]'s doc. Mirrors [ServerConfigRepository]'s
 * servers/activeServerId/serverConfig.
 */
class ServerState {
    val servers = WarmedFlow<List<ServerProfile>>(emptyList())
    /** The first server that is on — see [ServerConfigRepository.activeProfile]. */
    val activeServerId = WarmedFlow<String?>(null)
    val enabledServerIds = WarmedFlow<Set<String>>(emptySet())
    val removedServers = WarmedFlow<List<RemovedServer>>(emptyList())
    /** When each server's lists last finished refreshing (epoch ms) — see [ServerSyncStatus]. */
    val lastSyncedAt = WarmedFlow<Map<String, Long>>(emptyMap())
    /** What each server can do — see [CapabilityRegistry]. */
    val capabilities = WarmedFlow<Map<String, ServerCapabilities>>(emptyMap())
    /** Servers that are on but could not be reached at the last request — see [ServerReachability]. */
    val unreachableServerIds = WarmedFlow<Set<String>>(emptySet())
    /** Whether any server is saved (on or off) — the setup splash is for when there is none. */
    val isConfigured = WarmedFlow(false)
    /** Whether there is anything to browse: a saved server, or music put on the phone itself (see [PhoneMusic]). The setup splash is for neither. */
    val hasLibrary = WarmedFlow(false)
}

/** The app's one [ServerState]: the data layer reads it by this name; screens are handed it through [AppState], so a test can give them another. */
val AppServerPrefs = ServerState()
