@file:OptIn(ExperimentalCoroutinesApi::class)

package com.musicplus.app.data

import com.musicplus.app.data.curation.Family
import com.musicplus.app.data.curation.Vibe
import com.musicplus.app.Album
import com.musicplus.app.Artist
import com.musicplus.app.Track
import com.musicplus.app.WriteOutcome
import com.musicplus.app.data.ServerLabels.labelledBy
import com.musicplus.app.data.playback.Candidate
import com.musicplus.app.data.playback.EndlessPlay
import com.musicplus.app.data.playback.SuggestionTier
import com.musicplus.app.data.playback.Suggestions
import com.thelightphone.sdk.LightConnectivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** How long [LibraryRepository.searchStream] waits for one server's live answer before leaving that server with its cached matches. */
private const val SEARCH_TIMEOUT_MS = 6_000L

private const val SEED_CHOICES = 20
private const val STYLE_CANDIDATES = 120
private const val SIMILAR_SONGS_WANTED = 20
private const val SIMILAR_SONGS_ENOUGH = 10
private const val SIMILAR_ARTISTS_WANTED = 3
private const val TOP_SONGS_PER_ARTIST = 8

/** What a search found. */
data class SearchResults(val artists: List<Artist>, val albums: List<Album>, val tracks: List<Track>)

/** How many songs [LibraryRepository.refreshAllSongs] asks for per page — large enough that a typical library finishes in a small handful of requests, small enough that each individual request/upsert stays quick. */
private const val ALL_SONGS_PAGE_SIZE = 500

/** Same idea for [LibraryRepository.refreshAlbumList]; 500 is also the most Navidrome's `getAlbumList2` will return per call. */
private const val ALBUM_LIST_PAGE_SIZE = 500

/**
 * Cache-then-network access to the server's ID3 library. Room is the source of
 * truth for what the UI observes; `refresh*` functions pull from Subsonic and
 * upsert, so screens stay responsive (and usable offline) between refreshes.
 *
 * Track.downloadStatus/localFilePath are joined against [downloadRepository]
 * at read time (see every `toTrack(...)` call below, and
 * TrackMapping.kt's [toTrack] doc) — previously always false/null coming out
 * of this repository, before it took a real dependency on the download queue
 * instead of leaving every caller to separately combine the two Flows
 * itself. Confirmed live, 2026-09-18 architecture review + this session's
 * own /grilling pass: this wasn't just a cosmetic gap — a downloaded track
 * played from any screen other than the download flow itself silently
 * streamed over the network instead of using the local file, since
 * localFilePath was always null too.
 */
class LibraryRepository(
    private val apiHolder: ApiLookup,
    private val artistDao: ArtistDao,
    private val albumDao: AlbumDao,
    private val trackDao: TrackDao,
    private val pendingMutationDao: PendingMutationDao,
    private val connectivity: LightConnectivity,
    private val downloadRepository: DownloadRepository,
    /** The servers whose content is shown — every list below follows it, so switching servers switches the lists. See [ServerConfigRepository.shownServerIds]. */
    private val shownServerIds: Flow<List<String>>,
    /** Runs every refresh below; shared with [PlaylistRepository]. */
    private val serverRefresh: ServerRefresh,
) {
    /**
     * The servers shown, and the phone itself: music dropped onto the phone with the Tool Manager ([PhoneMusic]) is listed with every server's
     * and is never switched off with one. Only for what is read from the database; the refreshes below still go to real servers only.
     */
    private val withPhone: Flow<List<String>> = shownServerIds.map { it + ServerScope.PHONE }

    fun observeArtists(): Flow<List<Artist>> =
        withPhone.flatMapLatest { artistDao.observeAll(it).retryOnTransientDbError() }.map { it.map { entity -> entity.toDomain() } }.labelledBy(ServerLabels::artists)

    fun observeAlbums(): Flow<List<Album>> =
        withPhone.flatMapLatest { albumDao.observeAll(it).retryOnTransientDbError() }.map { it.map { entity -> entity.toDomain() } }.labelledBy(ServerLabels::albums)

    fun observeAlbumsByArtist(artistId: String): Flow<List<Album>> =
        albumDao.observeByArtist(artistId).map { it.map { entity -> entity.toDomain() } }

    fun observeTracksByAlbum(albumId: String): Flow<List<Track>> =
        combine(trackDao.observeByAlbum(albumId).retryOnTransientDbError(), downloadRepository.observeAll()) { entities, downloads ->
            val byId = downloads.associateBy { it.songId }
            entities.map { it.toTrack(byId[it.id]) }
        }

    fun observeFavoriteArtists(): Flow<List<Artist>> =
        withPhone.flatMapLatest { artistDao.observeFavorites(it).retryOnTransientDbError() }.map { it.map { entity -> entity.toDomain() } }.labelledBy(ServerLabels::favoriteArtists)

    fun observeFavoriteAlbums(): Flow<List<Album>> =
        withPhone.flatMapLatest { albumDao.observeFavorites(it).retryOnTransientDbError() }.map { it.map { entity -> entity.toDomain() } }.labelledBy(ServerLabels::favoriteAlbums)

    fun observeFavoriteTracks(): Flow<List<Track>> =
        combine(withPhone.flatMapLatest { trackDao.observeFavorites(it).retryOnTransientDbError() }, downloadRepository.observeAll()) { entities, downloads ->
            val byId = downloads.associateBy { it.songId }
            entities.map { it.toTrack(byId[it.id]) }
        }.labelledBy(ServerLabels::favoriteTracks)

    /**
     * Every track in the library, not just ones already pulled in via an
     * album/playlist/search visit — see [refreshAllSongs], which this needs
     * to have actually run at least once for the flat "Songs" list to be
     * complete rather than just whatever happened to already be cached.
     */
    fun observeAllTracks(): Flow<List<Track>> =
        combine(withPhone.flatMapLatest { trackDao.observeAll(it).retryOnTransientDbError() }, downloadRepository.observeAll()) { entities, downloads ->
            val byId = downloads.associateBy { it.songId }
            entities.map { it.toTrack(byId[it.id]) }
        }.labelledBy(ServerLabels::tracks)

    /** Batch lookup by id, e.g. restoring a persisted queue (issue #27) — order isn't preserved, callers reorder against their own id list. Silently drops any id no longer in the local cache. */
    suspend fun getTracksByIds(ids: List<String>): List<Track> {
        val byId = downloadRepository.byId()
        return trackDao.getByIds(ids).map { it.toTrack(byId[it.id]) }
    }

    /**
     * Songs endless play could add after [queue], from the library already on the phone (so it works offline and on any server): by
     * the artists of the last few songs, by their genres, favorites, and a random sample. Only the last song's server, so ids never
     * cross servers. Ranking and filtering are [Suggestions]'s business, not this one's.
     */
    suspend fun endlessCandidates(queue: List<Track>): List<Candidate> {
        val seeds = queue.takeLast(Suggestions.TASTE_WINDOW)
        val serverId = EndlessPlay.sourceServer(seeds.mapNotNull { ServerScope.serverOf(it.id) }, ServerStandingNow.current()) ?: return emptyList()
        val downloads = downloadRepository.byId()
        fun List<TrackEntity>.asCandidates(taste: Boolean = false) = map { Candidate(it.toTrack(downloads[it.id]), SuggestionTier.LOCAL, taste) }
        val artists = seeds.mapNotNull { it.artistName }.distinct()
        val genres = albumDao.genresOf(seeds.mapNotNull { it.albumId }.distinct()).take(3)
        return buildList {
            if (artists.isNotEmpty()) addAll(trackDao.randomByArtists(serverId, artists, 30).asCandidates())
            for (genre in genres) addAll(trackDao.randomByGenre(serverId, genre, 30).asCandidates(taste = true))
            addAll(trackDao.randomStarred(serverId, 20).asCandidates())
            addAll(trackDao.randomSongs(serverId, 40).asCandidates())
        }
    }

    /** The songs whose files are downloaded to the phone, up to [limit] at random: what endless play can still replay when no server answers. */
    suspend fun downloadedCandidates(limit: Int): List<Candidate> {
        val ids = downloadRepository.byId().values.filter { it.status == DownloadStatus.COMPLETE }.map { it.songId }.shuffled().take(limit)
        if (ids.isEmpty()) return emptyList()
        return getTracksByIds(ids).map { Candidate(it, SuggestionTier.LOCAL) }
    }

    /** See [ServerRefresh.run]: shared by every `refresh*` function below, each just names itself (for the failure log) and does its own fetch-then-upsert as [action]. */
    private suspend fun refresh(label: String, ownerId: String? = null, action: suspend (MusicApi) -> Unit) = serverRefresh.run(label, ownerId, action)

    /** See [ServerRefresh.live]. */
    private fun live(api: MusicApi) = serverRefresh.live(api)

    // The four list refreshes below (and PlaylistRepository.refreshPlaylists)
    // all go through mirrorFromServer — see its doc for what they share: only
    // changed rows are written, and what the server has stopped listing is
    // removed, conservatively. ListRefresher decides *when* they run.

    /** When the phone's own heart wins over the server's answer, read fresh for each refresh: see [LocalStars]. Applied by every refresh, lists and details alike. */
    private suspend fun localStars() = pendingMutationDao.localStars()

    private val artistsMirror = MirrorSpec(
        label = "artists",
        idOf = ArtistEntity::id,
        cachedFor = { artistDao.getAllFor(it) },
        store = { rows, stars -> artistDao.upsertAll(artistDao.keepingLocalStars(rows, stars)) },
        delete = { artistDao.deleteByIds(it) },
        starred = Starred(ArtistEntity::starred) { row, on -> row.copy(starred = on) },
    )

    private val albumsMirror = MirrorSpec(
        label = "albums",
        idOf = AlbumEntity::id,
        cachedFor = { albumDao.getAllFor(it) },
        store = { rows, stars -> albumDao.upsertAll(albumDao.keepingLocalStars(rows, stars)) },
        delete = { albumDao.deleteByIds(it) },
        starred = Starred(AlbumEntity::starred) { row, on -> row.copy(starred = on) },
    )

    private val songsMirror = MirrorSpec(
        label = "songs",
        idOf = TrackEntity::id,
        cachedFor = { trackDao.getAllFor(it) },
        store = { rows, stars -> trackDao.upsertAll(trackDao.keepingLocalStars(rows, stars)) },
        delete = { trackDao.deleteByIds(it) },
        starred = Starred(TrackEntity::starred) { row, on -> row.copy(starred = on) },
    )

    suspend fun refreshArtists() = refresh("refreshArtists") { api ->
        mirrorCollection(api, ::live, artistsMirror, localStars(), fetchAll = { onPage -> onPage(api.getArtists().map { it.toEntity() }) })
    }

    /**
     * Every album, not a first page of them — this used to ask for 50 and stop,
     * so an album list past that size only ever held whatever else had been
     * pulled in by visiting artists. Always the full alphabetical listing:
     * anything else (newest, recent, ...) is a subset, and [mirrorFromServer]
     * would take everything outside the subset for deleted.
     */
    suspend fun refreshAlbumList() = refresh("refreshAlbumList") { api ->
        mirrorCollection(
            api, ::live, albumsMirror, localStars(),
            fetchAll = { onPage ->
                pageThrough(
                    idOf = AlbumEntity::id,
                    fetchPage = { offset -> api.getAlbumList(ALBUM_LIST_PAGE_SIZE, offset).map { it.toEntity() } },
                    onPage = onPage,
                )
            },
        )
    }

    suspend fun refreshArtistDetail(artistId: String) = refresh("refreshArtistDetail($artistId)", ownerId = artistId) { api ->
        val detail = api.getArtist(artistId) ?: return@refresh
        if (!live(api)) return@refresh
        albumDao.upsertAll(albumDao.keepingLocalStars(detail.albums.map { it.toEntity() }, localStars()))
    }

    suspend fun refreshAlbumDetail(albumId: String) = refresh("refreshAlbumDetail($albumId)", ownerId = albumId) { api ->
        val detail = api.getAlbum(albumId) ?: return@refresh
        if (!live(api)) return@refresh
        trackDao.upsertAll(trackDao.keepingLocalStars(detail.songs.map { it.toTrackEntity() }, localStars()))
    }

    /**
     * Pages through [SubsonicApi.getSongsPage] to the end (see [pageThrough]),
     * writing as it goes — needed because [observeAllTracks]'s flat "Songs"
     * list is otherwise only as complete as whichever albums/playlists/
     * searches happen to have been visited already. A real library can be
     * several thousand tracks; writing page by page means the list is already
     * populating while later pages are still loading, rather than one long
     * wait before anything shows. Songs the person has downloaded are never
     * removed, even if the server no longer lists them — the file is theirs.
     */
    suspend fun refreshAllSongs() = refresh("refreshAllSongs") { api ->
        mirrorCollection(
            api, ::live, songsMirror, localStars(),
            fetchAll = { onPage ->
                pageThrough(
                    idOf = TrackEntity::id,
                    fetchPage = { offset -> api.getSongsPage(songCount = ALL_SONGS_PAGE_SIZE, songOffset = offset).map { it.toTrackEntity() } },
                    onPage = onPage,
                )
            },
            keep = { candidates ->
                val downloaded = downloadRepository.byId().keys
                candidates.filterTo(HashSet()) { it in downloaded }
            },
        )
    }

    /**
     * The Favorites page's refresh: one `getStarred2` call gives every starred
     * artist, album and song, so favorites made (or undone) from another
     * client show up without walking the whole library — see [mirrorStarred].
     */
    suspend fun refreshFavorites() = refresh("refreshFavorites") { api ->
        // A server without favorites has nothing to bring down, and its hearts live on the phone only: mirroring an
        // empty (or unanswerable) list would erase them.
        if (!ServerStandingNow.current().keepsFavorites(api.serverId)) return@refresh
        val starred = api.getStarred()
        val pending = pendingMutationDao.pendingFavoriteIds()
        mirrorStarred(
            label = "favorite artists",
            fetched = starred.artists.map { it.toEntity().copy(starred = true) },
            idOf = ArtistEntity::id,
            cachedByIds = { artistDao.getByIds(it) },
            write = { artistDao.upsertAll(it) },
            localStarredIds = { artistDao.getStarredIds(api.serverId) },
            clearStarred = { artistDao.clearStarred(it) },
            pending = pending,
        )
        mirrorStarred(
            label = "favorite albums",
            fetched = starred.albums.map { it.toEntity().copy(starred = true) },
            idOf = AlbumEntity::id,
            cachedByIds = { albumDao.getByIds(it) },
            write = { albumDao.upsertAll(it) },
            localStarredIds = { albumDao.getStarredIds(api.serverId) },
            clearStarred = { albumDao.clearStarred(it) },
            pending = pending,
        )
        mirrorStarred(
            label = "favorite songs",
            fetched = starred.songs.map { it.toTrackEntity().copy(starred = true) },
            idOf = TrackEntity::id,
            cachedByIds = { trackDao.getByIds(it) },
            write = { trackDao.upsertAll(it) },
            localStarredIds = { trackDao.getStarredIds(api.serverId) },
            clearStarred = { trackDao.clearStarred(it) },
            pending = pending,
        )
    }

    /**
     * Search across every server that is on. What is already cached shows at once (the same LIKE-match fallback a
     * server that cannot be reached always got, see [TrackDao.search]'s doc, so a server that is down still
     * contributes what is cached); then each server's live `search3` result replaces that server's cached slice as
     * it arrives (relevance-ranked and full-catalog, not just what is cached). A server that has not answered within
     * [SEARCH_TIMEOUT_MS] is left with its cached slice, so one slow server never holds the results up. Offline, only
     * the cached results are emitted. Forgejo issue #45 is why the cached fallback exists at all.
     */
    fun searchStream(query: String): Flow<SearchResults> = channelFlow {
        if (query.isBlank()) {
            send(SearchResults(emptyList(), emptyList(), emptyList()))
            return@channelFlow
        }
        val servers = shownServerIds.first()
        val local = searchLocal(query)
        send(labelled(local))
        if (!connectivity.currentStatus.isConnected) return@channelFlow

        val downloadsById = downloadRepository.byId()
        val stars = localStars()
        val live = HashMap<String, SearchResults>()
        val lock = Mutex()
        suspend fun merged(): SearchResults {
            fun <T> pick(id: String, fromLive: (SearchResults) -> List<T>, fromLocal: List<T>, serverOf: (T) -> String?) =
                live[id]?.let(fromLive) ?: fromLocal.filter { serverOf(it) == id }
            // Interleaved by rank, each server's best match first, so no server's results sit below another's whole page.
            return labelled(
                SearchResults(
                    interleave((servers + ServerScope.PHONE).map { id -> pick(id, { it.artists }, local.artists) { ServerScope.serverOf(it.id) } }),
                    interleave((servers + ServerScope.PHONE).map { id -> pick(id, { it.albums }, local.albums) { ServerScope.serverOf(it.id) } }),
                    interleave((servers + ServerScope.PHONE).map { id -> pick(id, { it.tracks }, local.tracks) { ServerScope.serverOf(it.id) } }),
                ),
            )
        }
        coroutineScope {
            for (id in servers) {
                launch {
                    val api = apiHolder.forServer(id) ?: return@launch
                    val result = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                        try {
                            api.search(query)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            AppLogger.e("LibraryRepository", "search(\"$query\") failed on server $id, keeping its cached matches", e)
                            null
                        }
                    } ?: return@launch
                    lock.withLock {
                        live[id] = SearchResults(
                            artistDao.keepingLocalStars(result.artists.map { it.toEntity() }, stars).map { it.toDomain() },
                            albumDao.keepingLocalStars(result.albums.map { it.toEntity() }, stars).map { it.toDomain() },
                            trackDao.keepingLocalStars(result.songs.map { it.toTrackEntity() }, stars).map { it.toTrack(downloadsById[it.id]) },
                        )
                        send(merged())
                    }
                }
            }
        }
    }

    /** First of each list, then second of each, and so on. */
    private fun <T> interleave(lists: List<List<T>>): List<T> {
        val longest = lists.maxOfOrNull { it.size } ?: return emptyList()
        return buildList { for (rank in 0 until longest) for (list in lists) list.getOrNull(rank)?.let { add(it) } }
    }

    private suspend fun labelled(results: SearchResults): SearchResults {
        val shared = withAlbumArt(results)
        return SearchResults(ServerLabels.artists(shared.artists), ServerLabels.albums(shared.albums), ServerLabels.tracks(shared.tracks))
    }

    private suspend fun searchLocal(query: String): SearchResults {
        val servers = withPhone.first()
        val downloadsById = downloadRepository.byId()
        return SearchResults(
            artistDao.search(query, servers).map { it.toDomain() },
            albumDao.search(query, servers).map { it.toDomain() },
            trackDao.search(query, servers).map { it.toTrack(downloadsById[it.id]) },
        )
    }

    /**
     * Gives every song of an album the album's picture. A server hands each song its own cover-art id even when the picture is the
     * same one (Navidrome's per-song `mf-` ids), and the art cache is keyed by that id, so a list of songs from one album fetched the
     * same picture once per song as each scrolled into view (reported live in search, 2026-12-08). The album's own id is shared by all its
     * songs: taken from the album when it is known (in the results, else in the library cache), else the first song of the album that
     * has one stands for all of them. A song with no album keeps its own.
     */
    private suspend fun withAlbumArt(results: SearchResults): SearchResults {
        val albumIds = results.tracks.mapNotNullTo(LinkedHashSet()) { it.albumId }
        if (albumIds.isEmpty()) return results
        val known = HashMap<String, String>()
        results.albums.forEach { album -> album.coverArtId?.let { known[album.id] = it } }
        val missing = albumIds.filter { it !in known }
        for (chunk in missing.chunked(500)) albumDao.getByIds(chunk).forEach { entity -> entity.coverArtId?.let { known[entity.id] = it } }
        return shareAlbumArt(results, known)
    }

    /**
     * ArtistDetailScreen's "Similar artists" section — fetched on demand
     * (only when the section is actually expanded), not cached in Room: this
     * doesn't need to survive offline the way the main library cache does.
     * No `connectivity.currentStatus.isConnected` pre-check the way the
     * refresh* functions above have — those guard a background cache
     * refresh where silently staying on stale data offline is the right
     * call; this is a direct, on-demand user action instead, so an offline/
     * failed call just falls through the same try/catch every other network
     * call here already uses. See [SubsonicApi.getSimilarArtists]'s doc for
     * which real endpoint this is (`getArtistInfo2`, not `getSimilarSongs2`).
     */
    suspend fun getSimilarArtists(artistId: String): List<Artist> {
        val api = apiHolder.forId(artistId) ?: return emptyList()
        return try {
            artistDao.keepingLocalStars(api.getSimilarArtists(artistId).map { it.toEntity() }, localStars()).map { it.toDomain() }
        } catch (e: Exception) {
            AppLogger.e("LibraryRepository", "getSimilarArtists($artistId) failed", e)
            emptyList()
        }
    }

    /** ArtistDetailScreen's "Top songs" section — same on-demand, not-Room-cached shape as [getSimilarArtists] above. [artistName] (not an id) — see [SubsonicApi.getTopSongs]'s doc for why. */
    suspend fun getTopSongs(artistId: String, artistName: String): List<Track> {
        // The artist's own server: with several servers on, "the active one" is meaningless, and another server has never heard of them.
        val api = apiHolder.forId(artistId) ?: return emptyList()
        return try {
            val downloadsById = downloadRepository.byId()
            trackDao.keepingLocalStars(api.getTopSongs(artistId, artistName).map { it.toTrackEntity() }, localStars()).map { it.toTrack(downloadsById[it.id]) }
        } catch (e: Exception) {
            AppLogger.e("LibraryRepository", "getTopSongs(\"$artistName\") failed", e)
            emptyList()
        }
    }

    /** The broad styles the shown servers' albums fall into, the biggest first: what endless play offers instead of every raw genre. Songs of a genre no style takes in are left out. */
    suspend fun styles(): List<Family> =
        albumDao.genreCounts(withPhone.first()).filter { Vibe.familyOf(it.genre) != null }
            .groupBy { Vibe.familyOf(it.genre)!! }.mapValues { (_, g) -> g.sumOf { it.albums } }
            .entries.sortedByDescending { it.value }.map { it.key }

    private suspend fun genresOfStyle(style: Family): List<String> =
        albumDao.genreCounts(withPhone.first()).map { it.genre }.filter { Vibe.familyOf(it) == style }

    /** Songs of [style] to start an endless play from, any shown server, in random order: the caller takes the first that can be played now. */
    suspend fun endlessSeedsIn(style: Family): List<Track> {
        val genres = genresOfStyle(style).ifEmpty { return emptyList() }
        val downloads = downloadRepository.byId()
        return trackDao.randomByGenresIn(withPhone.first(), genres, SEED_CHOICES).map { it.toTrack(downloads[it.id]) }
    }

    /** Endless play held to [style]: only songs of albums in its genres, from the shown servers. */
    suspend fun styleCandidates(style: Family): List<Candidate> {
        val genres = genresOfStyle(style).ifEmpty { return emptyList() }
        val downloads = downloadRepository.byId()
        return trackDao.randomByGenresIn(withPhone.first(), genres, STYLE_CANDIDATES).map { Candidate(it.toTrack(downloads[it.id]), SuggestionTier.LOCAL, matchesTaste = true) }
    }

    /**
     * Songs endless play can start from when nothing is queued, best first: a few favorites at random, then a few songs at random, all
     * from the servers shown. The caller takes the first that can be played now, so a server that is down does not stall the start.
     */
    suspend fun endlessSeeds(): List<Track> {
        val servers = withPhone.first()
        if (servers.isEmpty()) return emptyList()
        val downloads = downloadRepository.byId()
        return (trackDao.randomStarredIn(servers, SEED_CHOICES) + trackDao.randomIn(servers, SEED_CHOICES)).map { it.toTrack(downloads[it.id]) }
    }

    /**
     * Endless play's candidates from the server of the queue's last song: what that server finds similar to the song (best), then the
     * top songs of its similar artists. Nothing for a server that is off or unreachable, or that is known not to offer it; any failure
     * is an empty answer, since the local candidates are always there. A request that is slow is cut off by the caller, not here.
     */
    suspend fun serverEndlessCandidates(queue: List<Track>): List<Candidate> {
        val seed = queue.lastOrNull() ?: return emptyList()
        val serverId = ServerScope.serverOf(seed.id) ?: return emptyList()
        val standing = ServerStandingNow.current()
        if (!standing.usable(serverId)) return emptyList()
        val api = apiHolder.forId(seed.id) ?: return emptyList()
        return try {
            val downloads = downloadRepository.byId()
            val stars = localStars()
            suspend fun List<ApiSong>.asCandidates(tier: SuggestionTier) =
                trackDao.keepingLocalStars(map { it.toTrackEntity() }, stars).map { Candidate(it.toTrack(downloads[it.id]), tier) }
            val similar = if (standing.can(serverId, Capability.SIMILAR_SONGS)) api.getSimilarSongs(seed.id, SIMILAR_SONGS_WANTED).asCandidates(SuggestionTier.SIMILAR_SONGS) else emptyList()
            // Enough from the server's own idea of similar: leave the artists alone (3 more requests).
            if (similar.size >= SIMILAR_SONGS_ENOUGH) return similar
            val artists = seed.artistId?.let { api.getSimilarArtists(it, SIMILAR_ARTISTS_WANTED) }.orEmpty()
            similar + artists.flatMap { api.getTopSongs(it.id, it.name, TOP_SONGS_PER_ARTIST) }.asCandidates(SuggestionTier.SIMILAR_ARTISTS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("LibraryRepository", "endless play: the server's suggestions failed", e)
            emptyList()
        }
    }

    /** The ids of the exact same song (same artist, title and album) held by other servers than [songId]'s own. */
    suspend fun sameSongElsewhere(songId: String): List<String> {
        val song = trackDao.getByIds(listOf(songId)).firstOrNull() ?: return emptyList()
        return trackDao.findSame(song.title, song.artistName.orEmpty(), song.albumName.orEmpty(), ServerScope.serverOf(songId).orEmpty()).map { it.id }
    }

    /** Everything hearted on [serverId] as (type, id), for [SyncQueueRepository.sendPhoneOnlyFavorites]. */
    suspend fun localFavorites(serverId: String): List<Pair<FavoriteKind, String>> =
        artistDao.getStarredIds(serverId).map { FavoriteKind.ARTIST to it } +
            albumDao.getStarredIds(serverId).map { FavoriteKind.ALBUM to it } +
            trackDao.getStarredIds(serverId).map { FavoriteKind.TRACK to it }

    private fun ApiArtist.toEntity() = ArtistEntity(id, name, coverArtId, albumCount, starred)
    private fun ApiAlbum.toEntity() = AlbumEntity(id, name, artistId, artist, coverArtId, songCount, durationSec, year, genre, starred)

    private fun ArtistEntity.toDomain() = Artist(id, name, coverArtId, albumCount, starred)
    private fun AlbumEntity.toDomain() = Album(id, name, artistId, artistName, coverArtId, songCount, durationSec, year, starred)
    // ApiSong.toTrackEntity() / TrackEntity.toTrack() — see TrackMapping.kt.
}

/** The pure half of [LibraryRepository.withAlbumArt]: [albumArt] is the cover-art id of each album already known, by album id. */
internal fun shareAlbumArt(results: SearchResults, albumArt: Map<String, String>): SearchResults {
    val firstSong = HashMap<String, String>()
    for (track in results.tracks) {
        val albumId = track.albumId ?: continue
        val art = track.coverArtId ?: continue
        firstSong.getOrPut(albumId) { art }
    }
    return results.copy(
        tracks = results.tracks.map { track ->
            val albumId = track.albumId ?: return@map track
            val shared = albumArt[albumId] ?: firstSong[albumId] ?: return@map track
            if (shared == track.coverArtId) track else track.copy(coverArtId = shared)
        },
    )
}
