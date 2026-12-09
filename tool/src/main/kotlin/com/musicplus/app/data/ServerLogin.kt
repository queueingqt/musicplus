package com.musicplus.app.data

/** What a person typed into the add/edit server form. */
data class ServerDraft(
    val kind: ServerKind,
    val name: String,
    val baseUrl: String,
    val username: String,
    val password: String,
    /** Plex only: the token (typed, or handed back by the link), and what a link learned about the server. */
    val plexToken: String = "",
    val plexMachineId: String = "",
    val plexClientId: String = "",
    val plexAddresses: List<String> = emptyList(),
) {
    /** What is saved for this draft under [id]: a Jellyfin profile also holds the [auth] its login returned, a Plex one the [plex] identity it was confirmed with. */
    fun toProfile(id: String, auth: JellyfinAuthResult? = null, plex: PlexLink? = null) = ServerProfile(
        id = id,
        name = name.ifBlank { baseUrl },
        baseUrl = baseUrl.trimEnd('/'),
        username = username,
        password = password,
        kind = kind,
        jellyfinAccessToken = auth?.AccessToken,
        jellyfinUserId = auth?.User?.Id,
        plexToken = plexToken.takeIf { kind == ServerKind.PLEX },
        plexClientId = plex?.clientId,
        plexMachineId = plex?.machineId,
        plexAddresses = plex?.addresses.orEmpty(),
    )
}

/** What signing in to a Plex server settled: who this phone is to it, and which server it is. */
data class PlexLink(val clientId: String, val machineId: String, val addresses: List<String> = emptyList())

/** A typed Plex address made usable: `192.168.1.10` and `nas.local:32400` get a scheme, and a bare host the port Plex serves on. */
fun normalizePlexAddress(input: String): String {
    val trimmed = input.trim().trimEnd('/')
    if (trimmed.isEmpty()) return trimmed
    val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
    val authority = withScheme.substringAfter("://").substringBefore('/')
    return if (':' in authority) withScheme else withScheme.replaceFirst(authority, "$authority:32400")
}

/** What asking a server to accept a login came to. */
sealed interface LoginResult {
    /** The server took the login. [auth] is what Jellyfin handed back (null for a Subsonic server, which is asked again on every request). */
    data class Accepted(val auth: JellyfinAuthResult? = null, val plex: PlexLink? = null) : LoginResult

    /** The server answered and said no (a wrong password, an unknown user). */
    data class Rejected(val reason: String) : LoginResult

    /** The server could not be asked at all (no route, a bad address, a reply that is not from this kind of server). */
    data class Failed(val error: Throwable) : LoginResult
}

/**
 * Finds out whether a server takes a login, for either kind of server, so the add/edit screen keeps only its form and never builds a
 * client or knows which exception a backend throws to say "wrong password".
 */
class ServerLogin(
    private val jellyfinDeviceId: suspend () -> String,
    private val appVersion: String,
    private val checkSubsonic: suspend (ServerConfig) -> Result<Unit> = { config -> SubsonicClient(config).use { it.checkLogin() } },
    private val signInJellyfin: suspend (baseUrl: String, username: String, password: String, deviceId: String, appVersion: String) -> Result<JellyfinAuthResult> =
        ::authenticateJellyfin,
    private val checkPlex: suspend (PlexConfig) -> Result<String> = { config -> PlexClient(config).use { client -> client.checkLogin().mapCatching { client.machineId() } } },
) {
    /** Asks the server. A Subsonic one is asked with [SubsonicClient.checkLogin], not a ping: a ping says OK to a wrong password on some servers (Bandcamp's). */
    suspend fun test(draft: ServerDraft): LoginResult {
        val baseUrl = draft.baseUrl.trimEnd('/')
        return when (draft.kind) {
            ServerKind.SUBSONIC -> checkSubsonic(ServerConfig(baseUrl, draft.username, draft.password)).fold(
                onSuccess = { LoginResult.Accepted() },
                onFailure = { if (it is SubsonicApiException) LoginResult.Rejected(it.message.orEmpty()) else LoginResult.Failed(it) },
            )
            ServerKind.JELLYFIN -> signInJellyfin(baseUrl, draft.username, draft.password, jellyfinDeviceId(), appVersion).fold(
                onSuccess = { LoginResult.Accepted(it) },
                onFailure = { if (it is JellyfinApiException) LoginResult.Rejected(it.message.orEmpty()) else LoginResult.Failed(it) },
            )
            ServerKind.PLEX -> {
                val clientId = draft.plexClientId.ifBlank { PlexIdentity.newClientId() }
                checkPlex(PlexConfig(baseUrl, draft.plexToken, clientId, draft.plexMachineId, draft.plexAddresses)).fold(
                    onSuccess = { machineId -> LoginResult.Accepted(plex = PlexLink(clientId, machineId.ifBlank { draft.plexMachineId }, draft.plexAddresses)) },
                    // A token the server does not know is a "no"; anything else (not Plex, not reachable) is not an answer to the login.
                    onFailure = { if (it is PlexApiException && (it.code == 401 || it.code == 403)) LoginResult.Rejected("The server did not accept the token") else LoginResult.Failed(it) },
                )
            }
        }
    }

    /**
     * What saving needs. A Jellyfin profile without its access token is not something the rest of the app can use, so it is signed in
     * here even if the person never tapped "Test connection"; a Subsonic one is saved as typed, whether or not the server can be
     * reached right now.
     */
    suspend fun forSaving(draft: ServerDraft): LoginResult =
        if (draft.kind == ServerKind.JELLYFIN || draft.kind == ServerKind.PLEX) test(draft) else LoginResult.Accepted()
}
