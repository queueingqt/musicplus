package com.musicplus.app.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The Plex Media Server JSON API's response shapes (https://developer.plex.tv/pms/), plus the two plex.tv answers used to sign in
 * ([PlexPin], [PlexResource]).
 *
 * A Plex server answers XML unless asked for `Accept: application/json`. Every JSON answer is one `MediaContainer`, holding its items
 * under a name that depends on what was asked: `Directory` for library sections, `Metadata` for anything with a rating key, `Hub`
 * for search. Plex omits fields rather than nulling them, so everything here has a default.
 */
internal val plexJson = Json { ignoreUnknownKeys = true; coerceInputValues = true }

@Serializable
data class PlexResponse(@SerialName("MediaContainer") val container: PlexContainer = PlexContainer())

@Serializable
data class PlexContainer(
    /** How many came back in *this* answer. */
    val size: Int = 0,
    /** How many there are altogether, when the server pages the result. */
    val totalSize: Int? = null,
    val machineIdentifier: String? = null,
    val version: String? = null,
    @SerialName("Directory") val directories: List<PlexDirectory> = emptyList(),
    @SerialName("Metadata") val metadata: List<PlexMetadata> = emptyList(),
    @SerialName("Hub") val hubs: List<PlexHub> = emptyList(),
)

/** A library section; [type] is `artist` for a music library. */
@Serializable
data class PlexDirectory(
    val key: String = "",
    val type: String = "",
    val title: String = "",
)

/** One group of search results: [type] is `artist`, `album` or `track` (or something that is not music). */
@Serializable
data class PlexHub(
    val type: String = "",
    @SerialName("Metadata") val metadata: List<PlexMetadata> = emptyList(),
)

/** An artist, album, track or playlist: Plex tells them apart by [type], and one shape carries all of them. */
@Serializable
data class PlexMetadata(
    val ratingKey: String = "",
    val type: String = "",
    val title: String = "",
    /** A track's own artist, sent only when it differs from the album artist. */
    val originalTitle: String? = null,
    /** The album, on a track; the artist, on an album. */
    val parentTitle: String? = null,
    /** The artist, on a track. */
    val grandparentTitle: String? = null,
    val parentRatingKey: String? = null,
    val grandparentRatingKey: String? = null,
    val thumb: String? = null,
    val parentThumb: String? = null,
    /** A playlist's mosaic cover. */
    val composite: String? = null,
    val year: Int? = null,
    /** The track number, on a track. */
    val index: Int? = null,
    /** Milliseconds. */
    val duration: Long? = null,
    /** How many tracks an album or playlist has. */
    val leafCount: Int? = null,
    /** How many albums an artist has. */
    val childCount: Int? = null,
    val viewCount: Int? = null,
    val ratingCount: Long? = null,
    /** 0-10: Plex's stars are worth two each. */
    val userRating: Float? = null,
    /** A track's entry *within a playlist*, which is not its rating key: the same song can be in a playlist twice. */
    val playlistItemID: Long? = null,
    @SerialName("Genre") val genres: List<PlexTag> = emptyList(),
    @SerialName("Media") val media: List<PlexMedia> = emptyList(),
)

@Serializable
data class PlexTag(val tag: String = "")

@Serializable
data class PlexMedia(
    @SerialName("Part") val parts: List<PlexPart> = emptyList(),
    val audioCodec: String? = null,
    val container: String? = null,
)

@Serializable
data class PlexPart(
    /** Where the original file is served from, e.g. `/library/parts/827/1700000000/file.flac`. */
    val key: String = "",
    val size: Long? = null,
    val container: String? = null,
    @SerialName("Stream") val streams: List<PlexStream> = emptyList(),
)

/** One stream inside a file: [streamType] 2 is audio, 4 is lyrics. */
@Serializable
data class PlexStream(
    val streamType: Int = 0,
    val key: String? = null,
)

// --- plex.tv, for signing in and finding the account's servers ---

/** A link code: the person types [code] at plex.tv/link, and [authToken] fills in once they have. */
@Serializable
data class PlexPin(
    val id: Long = 0,
    val code: String = "",
    val authToken: String? = null,
    /** Seconds the code stays good for. */
    val expiresIn: Int? = null,
)

@Serializable
data class PlexResource(
    val name: String = "",
    val clientIdentifier: String = "",
    /** Comma-separated: `server` for a Media Server, and things like `player` for a phone or a TV. */
    val provides: String = "",
    /** The token for this one server; for a server shared with the account it differs from the account's own token. */
    val accessToken: String? = null,
    val owned: Boolean = false,
    @SerialName("connections") val connections: List<PlexConnection> = emptyList(),
)

@Serializable
data class PlexConnection(
    val uri: String = "",
    val local: Boolean = false,
    val relay: Boolean = false,
)
