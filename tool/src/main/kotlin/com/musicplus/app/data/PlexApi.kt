package com.musicplus.app.data

import io.ktor.http.HttpMethod
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Endpoint-level Plex Media Server calls: the Plex-side twin of [SubsonicApi] and [JellyfinApi], implementing the same [MusicApi].
 *
 * **This class speaks the app's scoped ids, and the wire speaks the server's own** (see [ServerScope]): everything returned is scoped
 * to [serverId] here, and unscoped again before it reaches [PlexClient]. Plex's ids are rating keys, plain numbers, which never
 * contain `:`.
 *
 * How Plex differs from the other two, and what is done about it:
 *  - **No favourites.** Plex has star ratings, so a heart is a 5-star rating (10 on Plex's 0-10 scale) and anything rated 4 stars or
 *    more counts as starred.
 *  - **A song's file is named by a "part key", not by its id.** The key arrives with each song in a listing and is remembered; for a
 *    song seen only by id (a queue restored after a restart) the transcoder is asked to direct-play it, and anything that fetches a
 *    whole file looks the part up first, so a download is always the original.
 *  - **No Last.fm-style scrobble relay**, but a timeline report ([playReporter]) which Plex itself uses for "now playing", the resume
 *    position and marking a song played.
 *  - **Playlists** are changed by entry id, not by position (a song can be in one twice), and moved one entry at a time.
 */
class PlexApi(
    override val serverId: String,
    private val client: PlexClient,
) : MusicApi, PlayReporter {

    override val playReporter: PlayReporter get() = this

    override fun close() = client.close()

    /** Plex's feature set is documented by its own API, so nothing needs asking (see [CapabilityRegistry]). A relay of listens is not offered: see [scrobbler]. */
    override suspend fun probeCapabilities(): Map<Capability, Support> = mapOf(
        Capability.STAR to Support.YES,
        Capability.SCROBBLE to Support.NO,
        Capability.LYRICS to Support.YES,
        Capability.PLAYLIST_WRITE to Support.YES,
        // Sonically similar tracks need the server's sonic analysis (a Plex Pass feature); a server without it answers with none, and the caller carries on with other sources.
        Capability.SIMILAR_SONGS to Support.YES,
    )

    private val ids = ScopedIds(serverId, "PlexApi")
    private fun scopeId(id: String) = ids.scope(id)
    private fun native(id: String) = ids.native(id)

    /** Song id (the server's own) to where its original file is served from, filled as songs are listed. */
    private val partKeys = ConcurrentHashMap<String, String>()

    override suspend fun checkLogin(): Result<Unit> = client.checkLogin()
    override suspend fun ping(): Result<Unit> = client.ping()

    // --- Mapping to the shared DTOs ---

    private fun starred(rating: Float?) = (rating ?: 0f) >= STARRED_AT

    private fun PlexMetadata.toApiArtist() = ApiArtist(
        id = scopeId(ratingKey), name = title, coverArtId = thumb?.let(::scopeId),
        albumCount = childCount ?: 0, starred = starred(userRating),
    )

    private fun PlexMetadata.toApiAlbum() = ApiAlbum(
        id = scopeId(ratingKey), name = title, artist = parentTitle, artistId = parentRatingKey?.let(::scopeId),
        coverArtId = thumb?.let(::scopeId), songCount = leafCount ?: 0, durationSec = ((duration ?: 0L) / 1000).toInt(),
        year = year, genre = genres.firstOrNull()?.tag, starred = starred(userRating),
    )

    private fun PlexMetadata.toApiSong(): ApiSong {
        val part = media.firstOrNull()?.parts?.firstOrNull()
        if (part != null && part.key.isNotBlank()) partKeys[ratingKey] = part.key
        return ApiSong(
            id = scopeId(ratingKey), title = title, album = parentTitle, albumId = parentRatingKey?.let(::scopeId),
            // The album artist, for the name and the id both, so a song and its artist page agree (a compilation's own artist is in originalTitle).
            artist = grandparentTitle ?: originalTitle, artistId = grandparentRatingKey?.let(::scopeId),
            trackNumber = index, durationSec = ((duration ?: 0L) / 1000).toInt(),
            // The album's picture first: a song's own is usually the same one, and keyed by the album it is fetched once, not once per song.
            coverArtId = (parentThumb ?: thumb)?.let(::scopeId),
            suffix = part?.container ?: media.firstOrNull()?.container ?: media.firstOrNull()?.audioCodec,
            sizeBytes = part?.size, starred = starred(userRating),
        )
    }

    // --- Library ---

    private suspend fun musicSections(): List<String> =
        client.container("/library/sections").directories.filter { it.type == "artist" }.map { it.key }

    /** Everything of one [type] (8 artist, 9 album, 10 track) from every music section, alphabetical. */
    private suspend fun listAll(type: Int, extra: List<Pair<String, String>> = emptyList()): List<PlexMetadata> =
        musicSections().flatMap { client.allPages("/library/sections/$it/all", listOf("type" to type.toString(), "sort" to TITLE_SORT) + extra) }

    /**
     * One page of everything of one [type], across sections as if they were one list: a section is skipped whole while [offset] is
     * still past it, so only the pages that are wanted are fetched.
     */
    private suspend fun listPage(type: Int, size: Int, offset: Int): List<PlexMetadata> {
        var skip = offset
        val out = mutableListOf<PlexMetadata>()
        for (section in musicSections()) {
            val page = client.container(
                "/library/sections/$section/all",
                listOf("type" to type.toString(), "sort" to TITLE_SORT, "X-Plex-Container-Start" to skip.toString(), "X-Plex-Container-Size" to (size - out.size).toString()),
            )
            out += page.metadata
            if (out.size >= size) break
            skip = (skip - (page.totalSize ?: page.size)).coerceAtLeast(0)
        }
        return out
    }

    private suspend fun one(id: String): PlexMetadata? = client.container("/library/metadata/${native(id)}").metadata.firstOrNull()

    private suspend fun children(id: String): List<PlexMetadata> = client.allPages("/library/metadata/${native(id)}/children", emptyList())

    override suspend fun getArtists(): List<ApiArtist> = listAll(ARTIST).map { it.toApiArtist() }

    override suspend fun getArtist(id: String): ApiArtistDetail? {
        val artist = one(id) ?: return null
        val albums = children(id).filter { it.type == "album" }.map { it.toApiAlbum() }
        return ApiArtistDetail(
            id = scopeId(artist.ratingKey), name = artist.title, coverArtId = artist.thumb?.let(::scopeId),
            albumCount = albums.size, starred = starred(artist.userRating), albums = albums,
        )
    }

    override suspend fun getAlbumList(size: Int, offset: Int): List<ApiAlbum> = listPage(ALBUM, size, offset).map { it.toApiAlbum() }

    override suspend fun getAlbum(id: String): ApiAlbumDetail? {
        val album = one(id) ?: return null
        val songs = children(id).filter { it.type == "track" }.map { it.toApiSong() }
        return ApiAlbumDetail(
            id = scopeId(album.ratingKey), name = album.title, artist = album.parentTitle, artistId = album.parentRatingKey?.let(::scopeId),
            coverArtId = album.thumb?.let(::scopeId), songCount = songs.size, durationSec = songs.sumOf { it.durationSec },
            year = album.year, genre = album.genres.firstOrNull()?.tag, starred = starred(album.userRating), songs = songs,
        )
    }

    override suspend fun getSong(id: String): ApiSong? = one(id)?.takeIf { it.type == "track" }?.toApiSong()

    override suspend fun search(query: String, artistCount: Int, albumCount: Int, songCount: Int): ApiSearchResult {
        if (query.isBlank()) return ApiSearchResult()
        val hubs = client.container("/hubs/search", listOf("query" to query, "limit" to maxOf(artistCount, albumCount, songCount).toString())).hubs
        fun of(type: String) = hubs.filter { it.type == type }.flatMap { it.metadata }
        return ApiSearchResult(
            artists = of("artist").take(artistCount).map { it.toApiArtist() },
            albums = of("album").take(albumCount).map { it.toApiAlbum() },
            songs = of("track").take(songCount).map { it.toApiSong() },
        )
    }

    override suspend fun getSongsPage(songCount: Int, songOffset: Int): List<ApiSong> = listPage(TRACK, songCount, songOffset).map { it.toApiSong() }

    // --- Favourites, as ratings ---

    /** Everything rated, from `userRating>>0` (Plex's "greater than"); a server that ignores the filter sends it all, still with its ratings, so the answer holds either way. */
    override suspend fun getStarred(): ApiStarred {
        suspend fun rated(type: Int) = listAll(type, listOf("userRating>>" to "0")).filter { starred(it.userRating) }
        return ApiStarred(
            artists = rated(ARTIST).map { it.toApiArtist() },
            albums = rated(ALBUM).map { it.toApiAlbum() },
            songs = rated(TRACK).map { it.toApiSong() },
        )
    }

    override suspend fun star(id: String) = rate(id, 10)
    override suspend fun unstar(id: String) = rate(id, 0)

    private suspend fun rate(id: String, rating: Int) {
        client.send("/:/rate", listOf("key" to native(id), "identifier" to LIBRARY_IDENTIFIER, "rating" to rating.toString()))
    }

    // --- Playlists ---

    override suspend fun getPlaylists(): List<ApiPlaylist> =
        client.container("/playlists", listOf("playlistType" to "audio")).metadata.map { it.toApiPlaylist() }

    private fun PlexMetadata.toApiPlaylist() = ApiPlaylist(
        id = scopeId(ratingKey), name = title, songCount = leafCount ?: 0, durationSec = ((duration ?: 0L) / 1000).toInt(),
        coverArtId = (composite ?: thumb)?.let(::scopeId),
    )

    private suspend fun playlistItems(id: String): List<PlexMetadata> = client.allPages("/playlists/${native(id)}/items", emptyList())

    override suspend fun getPlaylist(id: String): ApiPlaylistDetail? {
        val playlist = client.container("/playlists/${native(id)}").metadata.firstOrNull() ?: return null
        val entries = playlistItems(id).map { it.toApiSong() }
        return ApiPlaylistDetail(
            id = scopeId(playlist.ratingKey), name = playlist.title, songCount = entries.size,
            durationSec = entries.sumOf { it.durationSec }, coverArtId = (playlist.composite ?: playlist.thumb)?.let(::scopeId), entries = entries,
        )
    }

    /** `server://<machine>/com.plexapp.plugins.library/library/metadata/<ids>`: how Plex is told which items. */
    private suspend fun itemUri(songIds: List<String>) =
        "server://${client.machineId()}/$LIBRARY_IDENTIFIER/library/metadata/${songIds.joinToString(",") { native(it) }}"

    /** Plex makes a playlist only with a `uri` naming its contents, so the songs go in here. An empty one is named by the library itself, which holds no songs to add. */
    override suspend fun createPlaylist(name: String, songIds: List<String>): ApiPlaylistDetail? {
        val contents = if (songIds.isEmpty()) "server://${client.machineId()}/$LIBRARY_IDENTIFIER" else itemUri(songIds)
        val created = client.container("/playlists", listOf("type" to "audio", "smart" to "0", "title" to name, "uri" to contents), HttpMethod.Post)
        val id = created.metadata.firstOrNull()?.ratingKey ?: return null
        return getPlaylist(scopeId(id))
    }

    override suspend fun renamePlaylist(playlistId: String, name: String) {
        client.send("/playlists/${native(playlistId)}", listOf("title" to name))
    }

    override suspend fun addSongToPlaylist(playlistId: String, songId: String) {
        client.send("/playlists/${native(playlistId)}/items", listOf("uri" to itemUri(listOf(songId))))
    }

    /** [songIndex] is a position in the *current* order; Plex removes by the entry's own id, so the entries are read fresh first. */
    override suspend fun removeSongFromPlaylist(playlistId: String, songIndex: Int) {
        val entry = playlistItems(playlistId).getOrNull(songIndex)?.playlistItemID ?: return
        client.send("/playlists/${native(playlistId)}/items/$entry", method = HttpMethod.Delete)
    }

    /**
     * Plex has no call that takes a whole new order, only "put this entry after that one", so the list is walked front to back and an
     * entry is moved only when it is not already where it belongs. Moves only, never add-then-delete: Plex ignores an add of a song
     * the playlist already holds, so a rebuild would delete the only copies. A refusal ends the pass, because every move after it
     * would be placed against an order the list is not in.
     */
    override suspend fun reorderPlaylist(playlistId: String, name: String, songIds: List<String>) {
        val entries = playlistItems(playlistId)
        require(entries.size == songIds.size) { "playlist has ${entries.size} songs, wanted ${songIds.size}" }
        val bySong = entries.groupBy { it.ratingKey }.mapValues { (_, v) -> v.mapNotNull { it.playlistItemID }.toMutableList() }
        val wanted = songIds.map { bySong[native(it)]?.removeFirstOrNull() ?: error("a song to reorder is not in the playlist") }
        val order = entries.mapNotNull { it.playlistItemID }.toMutableList()
        val id = native(playlistId)
        for ((i, entry) in wanted.withIndex()) {
            if (order.getOrNull(i) == entry) continue
            client.send("/playlists/$id/items/$entry/move", if (i == 0) emptyList() else listOf("after" to wanted[i - 1].toString()))
            order.remove(entry)
            order.add(i, entry)
        }
    }

    override suspend fun deletePlaylist(id: String) {
        client.send("/playlists/${native(id)}", method = HttpMethod.Delete)
    }

    // --- Audio ---

    /**
     * The original file when its part key is known, otherwise Plex's universal transcoder asked to direct-play (the original bytes
     * where the player can take them). A capped bitrate always goes through the transcoder, which produces MP3 whatever is asked.
     */
    override fun streamUrl(songId: String, maxBitRateKbps: Int?): String {
        val id = native(songId)
        val part = partKeys[id]
        if (maxBitRateKbps == null && part != null) return client.url(part, listOf("download" to "0"))
        return client.url(TRANSCODE, transcodeParams(id, maxBitRateKbps))
    }

    private fun transcodeParams(id: String, maxBitRateKbps: Int?): List<Pair<String, String>> = buildList {
        add("path" to "/library/metadata/$id")
        add("mediaIndex" to "0")
        add("partIndex" to "0")
        add("protocol" to "http")
        add("directPlay" to if (maxBitRateKbps == null) "1" else "0")
        add("directStream" to "1")
        maxBitRateKbps?.let { add("musicBitrate" to it.toString()) }
    }

    /** The original file's part key, from a listing if it was seen, else looked up. */
    private suspend fun partKey(id: String): String? =
        partKeys[id] ?: client.container("/library/metadata/$id").metadata.firstOrNull()?.also { it.toApiSong() }?.let { partKeys[id] }

    override suspend fun streamToFile(songId: String, destination: File, maxBitRateKbps: Int?, lease: FetchGate.Lease?) {
        val id = native(songId)
        if (maxBitRateKbps != null) {
            client.downloadToFile(TRANSCODE, destination, transcodeParams(id, maxBitRateKbps) + ("download" to "1"), lease)
            return
        }
        original(id, destination, lease)
    }

    override suspend fun downloadToFile(songId: String, destination: File, lease: FetchGate.Lease?) = original(native(songId), destination, lease)

    /**
     * The original file, asked for as a download (which Plex holds to the account's "Allow downloads" and serves even for a file whose
     * analysis it never finished); an account kept from downloading is refused that, and the same file is then asked for as a stream.
     */
    private suspend fun original(id: String, destination: File, lease: FetchGate.Lease?) {
        val part = partKey(id) ?: throw PlexApiException(404, "Plex has no file for this song")
        try {
            client.downloadToFile(part, destination, listOf("download" to "1"), lease)
        } catch (e: ServerRefusedException) {
            client.downloadToFile(part, destination, listOf("download" to "0"), lease)
        }
    }

    /** Plex hands out picture *paths*; its own resizer is asked for [size] pixels, since the stored art is routinely 2000px and several megabytes. */
    override suspend fun coverArtBytes(coverArtId: String, size: Int): ByteArray =
        client.bytes("/photo/:/transcode", listOf("width" to size.toString(), "height" to size.toString(), "minSize" to "1", "upscale" to "0", "url" to native(coverArtId)))

    /** Plex imports an `.lrc` beside a track like a subtitle, so lyrics arrive as another stream (type 4) inside the file, with their own key. */
    override suspend fun getLyrics(songId: String): List<ApiLyricEntry> {
        val streams = one(songId)?.media?.flatMap { it.parts }?.flatMap { it.streams }.orEmpty()
        val key = streams.firstOrNull { it.streamType == LYRIC_STREAM && !it.key.isNullOrBlank() }?.key ?: return emptyList()
        val raw = try {
            client.text(key)
        } catch (e: PlexApiException) {
            if (e.code == 404) return emptyList() else throw e
        }
        return parseLyrics(raw)?.let { listOf(it) } ?: emptyList()
    }

    override suspend fun getSimilarArtists(artistId: String, count: Int): List<ApiArtist> = emptyList()

    /** Plex's popularity is `ratingCount`, the listener count in its music metadata; ties and servers without it fall back to plays here. */
    override suspend fun getTopSongs(artistId: String, artistName: String, count: Int): List<ApiSong> =
        client.allPages("/library/metadata/${native(artistId)}/allLeaves", emptyList())
            .sortedWith(compareByDescending<PlexMetadata> { it.ratingCount ?: 0L }.thenByDescending { it.viewCount ?: 0 })
            .take(count).map { it.toApiSong() }

    /** The sonically nearest songs (what Plexamp's Track Radio uses); empty where the server has not analysed its music. */
    override suspend fun getSimilarSongs(songId: String, count: Int): List<ApiSong> = try {
        client.container("/library/metadata/${native(songId)}/nearest", listOf("limit" to count.toString()))
            .metadata.filter { it.type == "track" }.map { it.toApiSong() }
    } catch (e: PlexApiException) {
        if (e.code == 404 || e.code == 400) emptyList() else throw e
    }

    // --- Playback reporting: Plex's timeline, which drives its "now playing", resume position and played mark ---

    override suspend fun reportPlaybackStart(songId: String, positionMs: Long, playSessionId: String) =
        timeline(songId, "playing", positionMs, playSessionId)

    override suspend fun reportPlaybackProgress(songId: String, positionMs: Long, isPaused: Boolean, playSessionId: String) =
        timeline(songId, if (isPaused) "paused" else "playing", positionMs, playSessionId)

    override suspend fun reportPlaybackStopped(songId: String, positionMs: Long, playSessionId: String) =
        timeline(songId, "stopped", positionMs, playSessionId)

    private suspend fun timeline(songId: String, state: String, positionMs: Long, sessionId: String) {
        val id = native(songId)
        client.send(
            "/:/timeline",
            listOf(
                "ratingKey" to id, "key" to "/library/metadata/$id", "identifier" to LIBRARY_IDENTIFIER,
                "state" to state, "time" to positionMs.coerceAtLeast(0L).toString(), "hasMDE" to "1",
                "X-Plex-Session-Identifier" to sessionId,
            ),
            HttpMethod.Get,
        )
    }

    companion object {
        private const val ARTIST = 8
        private const val ALBUM = 9
        private const val TRACK = 10

        /** Pages are offsets into a result set: without an order the server may hand rows back differently each time, dropping some and repeating others across a page boundary. */
        private const val TITLE_SORT = "titleSort:asc"
        private const val TRANSCODE = "/music/:/transcode/universal/start.mp3"
        private const val LIBRARY_IDENTIFIER = "com.plexapp.plugins.library"
        private const val LYRIC_STREAM = 4

        /** Plex rates 0-10, two to a star: 4 stars and up count as starred. */
        private const val STARRED_AT = 8f
    }
}

private val LRC_LINE = Regex("""^\[(\d+):(\d+(?:\.\d+)?)](.*)$""")

/** An `.lrc` file's lines with their times, or a plain sheet of lines when it has no timestamps; null for an empty file. */
internal fun parseLyrics(raw: String): ApiLyricEntry? {
    val lines = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    val timed = lines.mapNotNull { line ->
        LRC_LINE.matchEntire(line)?.let { m -> ApiLyricLine(((m.groupValues[1].toLong() * 60 + m.groupValues[2].toDouble()) * 1000).toLong(), m.groupValues[3].trim()) }
    }
    if (timed.isNotEmpty()) return ApiLyricEntry(kind = null, synced = true, lines = timed)
    val plain = lines.filterNot { it.startsWith("[") && it.endsWith("]") }
    return if (plain.isEmpty()) null else ApiLyricEntry(kind = null, synced = false, lines = plain.map { ApiLyricLine(null, it) })
}
