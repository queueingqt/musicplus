package com.musicplus.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ArtistDao {
    /** Every list below is limited to [serverIds], the servers whose content is being shown (see [ServerScope]). */
    @Query("SELECT * FROM artists WHERE ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) ORDER BY name COLLATE NOCASE")
    fun observeAll(serverIds: List<String>): Flow<List<ArtistEntity>>

    @Query("SELECT * FROM artists WHERE id = :id")
    suspend fun getById(id: String): ArtistEntity?

    @Query("SELECT * FROM artists WHERE starred = 1 AND ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) ORDER BY name COLLATE NOCASE")
    fun observeFavorites(serverIds: List<String>): Flow<List<ArtistEntity>>

    /** See [TrackDao.search]'s doc — same local-cache fallback, same LIKE-match shape. */
    @Query("SELECT * FROM artists WHERE name LIKE '%' || :query || '%' AND ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) LIMIT :limit")
    suspend fun search(query: String, serverIds: List<String>, limit: Int = 50): List<ArtistEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(artists: List<ArtistEntity>)

    @Query("UPDATE artists SET starred = :starred WHERE id = :id")
    suspend fun setStarred(id: String, starred: Boolean)

    @Query("SELECT id FROM artists WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getIdsFor(serverId: String): List<String>

    /** One server's snapshot for [mirrorFromServer]'s diff — never observed, only read once per refresh pass. It must be per-server: a mirror pass removes whatever it doesn't see, and must never see another server's rows as missing. */
    @Query("SELECT * FROM artists WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getAllFor(serverId: String): List<ArtistEntity>

    @Query("SELECT * FROM artists WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<ArtistEntity>

    @Query("SELECT id FROM artists WHERE starred = 1 AND ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getStarredIds(serverId: String): List<String>

    @Query("UPDATE artists SET starred = 0 WHERE id IN (:ids)")
    suspend fun clearStarred(ids: List<String>)

    @Query("DELETE FROM artists WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM artists")
    suspend fun deleteAll()
}

@Dao
interface AlbumDao {
    @Query("SELECT * FROM albums WHERE ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) ORDER BY name COLLATE NOCASE")
    fun observeAll(serverIds: List<String>): Flow<List<AlbumEntity>>

    // Year, then name, then id: the last two make the order the same every time. Without them, albums of the same year (and every album with no
    // year) came back in whatever order the rows were stored, and a refresh rewrites rows, so the artist page reshuffled a few seconds after it opened.
    @Query("SELECT * FROM albums WHERE artistId = :artistId ORDER BY year IS NULL, year, name COLLATE NOCASE, id")
    fun observeByArtist(artistId: String): Flow<List<AlbumEntity>>

    @Query("SELECT * FROM albums WHERE id = :id")
    suspend fun getById(id: String): AlbumEntity?

    /** Each of these albums' genre (null where it has none): the family endless play files a song under. */
    @Query("SELECT id, genre FROM albums WHERE id IN (:ids)")
    suspend fun genreById(ids: List<String>): List<AlbumGenre>

    /** Every genre the shown servers' albums carry, with how many albums, biggest first: endless play's "choose a genre" list. Spellings that differ only in case are one. */
    @Query(
        "SELECT MIN(genre) AS genre, COUNT(*) AS albums FROM albums WHERE ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) " +
            "AND genre IS NOT NULL AND genre != '' GROUP BY genre COLLATE NOCASE ORDER BY albums DESC, genre COLLATE NOCASE",
    )
    suspend fun genreCounts(serverIds: List<String>): List<GenreCount>

    /** The genres the library holds for these albums, for endless play's idea of what is being played. */
    @Query("SELECT DISTINCT genre FROM albums WHERE id IN (:ids) AND genre IS NOT NULL AND genre != ''")
    suspend fun genresOf(ids: List<String>): List<String>

    @Query("SELECT * FROM albums WHERE starred = 1 AND ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) ORDER BY name COLLATE NOCASE")
    fun observeFavorites(serverIds: List<String>): Flow<List<AlbumEntity>>

    /** See [TrackDao.search]'s doc — same local-cache fallback, same LIKE-match shape. */
    @Query("SELECT * FROM albums WHERE (name LIKE '%' || :query || '%' OR artistName LIKE '%' || :query || '%') AND ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) LIMIT :limit")
    suspend fun search(query: String, serverIds: List<String>, limit: Int = 50): List<AlbumEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(albums: List<AlbumEntity>)

    @Query("UPDATE albums SET starred = :starred WHERE id = :id")
    suspend fun setStarred(id: String, starred: Boolean)

    @Query("SELECT id FROM albums WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getIdsFor(serverId: String): List<String>

    /** See [ArtistDao.getAllFor]. */
    @Query("SELECT * FROM albums WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getAllFor(serverId: String): List<AlbumEntity>

    @Query("SELECT * FROM albums WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<AlbumEntity>

    @Query("SELECT id FROM albums WHERE starred = 1 AND ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getStarredIds(serverId: String): List<String>

    @Query("UPDATE albums SET starred = 0 WHERE id IN (:ids)")
    suspend fun clearStarred(ids: List<String>)

    @Query("DELETE FROM albums WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM albums")
    suspend fun deleteAll()
}

@Dao
interface TrackDao {
    @Query("SELECT * FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) ORDER BY title COLLATE NOCASE")
    fun observeAll(serverIds: List<String>): Flow<List<TrackEntity>>

    // Track numbers repeat on a multi-disc album (disc 1 track 1, disc 2 track 1) and are missing on some songs; the title and id keep ties in one order.
    @Query("SELECT * FROM tracks WHERE albumId = :albumId ORDER BY trackNumber IS NULL, trackNumber, title COLLATE NOCASE, id")
    fun observeByAlbum(albumId: String): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE id = :id")
    suspend fun getById(id: String): TrackEntity?

    // The four below feed endless play's local suggestions (LibraryRepository.endlessCandidates): a random sample of one server's songs,
    // narrowed by what is being played. RANDOM() so a repeated top-up does not return the same rows.
    @Query("SELECT * FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId AND artistName COLLATE NOCASE IN (:artistNames) ORDER BY RANDOM() LIMIT :limit")
    suspend fun randomByArtists(serverId: String, artistNames: List<String>, limit: Int): List<TrackEntity>

    @Query(
        "SELECT * FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId " +
            "AND albumId IN (SELECT id FROM albums WHERE genre = :genre COLLATE NOCASE) ORDER BY RANDOM() LIMIT :limit",
    )
    suspend fun randomByGenre(serverId: String, genre: String, limit: Int): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId AND starred = 1 ORDER BY RANDOM() LIMIT :limit")
    suspend fun randomStarred(serverId: String, limit: Int): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId ORDER BY RANDOM() LIMIT :limit")
    suspend fun randomSongs(serverId: String, limit: Int): List<TrackEntity>

    // Where endless play starts from when nothing is queued (LibraryRepository.endlessSeeds): across every server shown, not one.
    @Query("SELECT * FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) AND starred = 1 ORDER BY RANDOM() LIMIT :limit")
    suspend fun randomStarredIn(serverIds: List<String>, limit: Int): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) ORDER BY RANDOM() LIMIT :limit")
    suspend fun randomIn(serverIds: List<String>, limit: Int): List<TrackEntity>

    // Endless play locked to a style (LibraryRepository.endlessSeedsIn / styleCandidates): the songs of albums filed under any of these genres, on any shown server.
    @Query(
        "SELECT * FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) " +
            "AND albumId IN (SELECT id FROM albums WHERE genre COLLATE NOCASE IN (:genres)) ORDER BY RANDOM() LIMIT :limit",
    )
    suspend fun randomByGenresIn(serverIds: List<String>, genres: List<String>, limit: Int): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<TrackEntity>

    /** The same song (title, artist and album all equal, ignoring case) as held by any server other than [excludedServerId]. */
    @Query(
        "SELECT * FROM tracks WHERE title = :title COLLATE NOCASE AND COALESCE(artistName, '') = :artist COLLATE NOCASE " +
            "AND COALESCE(albumName, '') = :album COLLATE NOCASE AND ${ServerScope.SQL_SERVER_OF_ID} != :excludedServerId",
    )
    suspend fun findSame(title: String, artist: String, album: String, excludedServerId: String): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE starred = 1 AND ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) ORDER BY title COLLATE NOCASE")
    fun observeFavorites(serverIds: List<String>): Flow<List<TrackEntity>>

    /**
     * [LibraryRepository.search]'s offline/failed-request fallback — the live
     * search hits Subsonic's own `search3` (relevance-ranked, full-catalog,
     * not just what's already cached), but that's unusable when offline or
     * when the configured server is unreachable (e.g. a Tailscale-hosted
     * server with Tailscale disconnected — the exact case reported live,
     * 2026-09-18, that this fallback exists for). A plain `LIKE` match
     * against whatever's already in Room is worse (substring-only, no
     * relevance ranking, and only covers tracks/albums/artists actually
     * cached locally) but far better than the blank results this screen
     * showed before. `limit` matches search3's own default page size so the
     * two code paths feel similar in scale.
     */
    @Query("SELECT * FROM tracks WHERE (title LIKE '%' || :query || '%' OR artistName LIKE '%' || :query || '%') AND ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) LIMIT :limit")
    suspend fun search(query: String, serverIds: List<String>, limit: Int = 50): List<TrackEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(tracks: List<TrackEntity>)

    @Query("UPDATE tracks SET starred = :starred WHERE id = :id")
    suspend fun setStarred(id: String, starred: Boolean)

    @Query("SELECT id FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getIdsFor(serverId: String): List<String>

    /** See [ArtistDao.getAllFor]. */
    @Query("SELECT * FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getAllFor(serverId: String): List<TrackEntity>

    @Query("SELECT id FROM tracks WHERE starred = 1 AND ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getStarredIds(serverId: String): List<String>

    @Query("UPDATE tracks SET starred = 0 WHERE id IN (:ids)")
    suspend fun clearStarred(ids: List<String>)

    @Query("DELETE FROM tracks WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM tracks")
    suspend fun deleteAll()
}

@Dao
interface PlaylistDao {
    @Query("SELECT * FROM playlists WHERE ${ServerScope.SQL_SERVER_OF_ID} IN (:serverIds) ORDER BY name COLLATE NOCASE")
    fun observeAll(serverIds: List<String>): Flow<List<PlaylistEntity>>

    @Query("SELECT * FROM playlists WHERE id = :id")
    fun observeById(id: String): Flow<PlaylistEntity?>

    @Query("SELECT * FROM playlists WHERE id = :id")
    suspend fun getById(id: String): PlaylistEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(playlist: PlaylistEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(playlists: List<PlaylistEntity>)

    @Query("DELETE FROM playlists WHERE id = :id")
    suspend fun delete(id: String)

    @Query("SELECT id FROM playlists WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getIdsFor(serverId: String): List<String>

    /** See [ArtistDao.getAllFor]. */
    @Query("SELECT * FROM playlists WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun getAllFor(serverId: String): List<PlaylistEntity>

    @Query("DELETE FROM playlist_tracks WHERE playlistId IN (:ids)")
    suspend fun clearTracksFor(ids: List<String>)

    @Query("DELETE FROM playlists WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    /** Playlists the server no longer lists, with their membership rows — see [mirrorFromServer]. */
    @Transaction
    suspend fun deleteWithTracks(ids: List<String>) {
        clearTracksFor(ids)
        deleteByIds(ids)
    }

    @Query(
        """
        SELECT tracks.* FROM tracks
        INNER JOIN playlist_tracks ON tracks.id = playlist_tracks.songId
        WHERE playlist_tracks.playlistId = :playlistId
        ORDER BY playlist_tracks.position
        """,
    )
    fun observeTracks(playlistId: String): Flow<List<TrackEntity>>

    @Query("SELECT songId FROM playlist_tracks WHERE playlistId = :playlistId ORDER BY position")
    suspend fun getSongIdsInOrder(playlistId: String): List<String>

    /** Every playlist's songs, for the lists that say which playlists have audio on the phone (see [OnPhoneIndex]). */
    @Query("SELECT playlistId, songId FROM playlist_tracks")
    fun observeMemberships(): Flow<List<PlaylistMembership>>

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId")
    suspend fun clearTracks(playlistId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTracks(tracks: List<PlaylistTrackEntity>)

    /** Wholesale re-sync of one playlist's membership/order after a server refresh. */
    @Transaction
    suspend fun replaceTracks(playlistId: String, tracks: List<PlaylistTrackEntity>) {
        clearTracks(playlistId)
        insertTracks(tracks)
    }

    @Query("UPDATE playlists SET id = :newId WHERE id = :oldId")
    suspend fun reassignId(oldId: String, newId: String)

    @Query("UPDATE playlist_tracks SET playlistId = :newId WHERE playlistId = :oldId")
    suspend fun reassignTracksPlaylistId(oldId: String, newId: String)

    /**
     * Swaps a locally-generated placeholder playlist id for the real server id
     * once an offline "create playlist" mutation finally syncs — see
     * [SyncQueueRepository]'s PLAYLIST_CREATE replay. Both the playlist row
     * itself and its membership rows move together in one transaction so the
     * UI never observes a moment where the playlist exists but looks empty
     * (or vice versa).
     */
    @Transaction
    suspend fun reassignPlaylistId(oldId: String, newId: String) {
        reassignTracksPlaylistId(oldId, newId)
        reassignId(oldId, newId)
    }

    @Query("DELETE FROM playlists")
    suspend fun deleteAllPlaylists()

    @Query("DELETE FROM playlist_tracks")
    suspend fun deleteAllPlaylistTracks()

    @Transaction
    suspend fun deleteAll() {
        deleteAllPlaylistTracks()
        deleteAllPlaylists()
    }
}

@Dao
interface PendingMutationDao {
    @Query("SELECT * FROM pending_mutations ORDER BY id ASC")
    fun observeAll(): Flow<List<PendingMutationEntity>>

    @Query("SELECT * FROM pending_mutations ORDER BY id ASC")
    suspend fun getAllInOrder(): List<PendingMutationEntity>

    @Query("SELECT COUNT(*) FROM pending_mutations")
    fun observeCount(): Flow<Int>

    @Query("SELECT EXISTS(SELECT 1 FROM pending_mutations WHERE type = :type AND targetId = :targetId)")
    fun observePendingForTarget(type: String, targetId: String): Flow<Boolean>

    /** Every target with a still-queued mutation of [type] — a refresh must not overwrite (or undo) what the user just did offline. */
    @Query("SELECT targetId FROM pending_mutations WHERE type = :type")
    suspend fun getTargetIdsByType(type: String): List<String>

    @Insert
    suspend fun insert(mutation: PendingMutationEntity): Long

    @Query("DELETE FROM pending_mutations WHERE id = :id")
    suspend fun delete(id: Long)

    /** Drops every still-pending mutation targeting [targetId] — used when a playlist is deleted, so a queued add-track/rename/etc against it isn't replayed against a playlist that's already gone. */
    @Query("DELETE FROM pending_mutations WHERE targetId = :targetId")
    suspend fun deleteForTarget(targetId: String)

    /** Retargets every still-pending mutation from a placeholder id to the real server id — see PLAYLIST_CREATE replay. */
    @Query("UPDATE pending_mutations SET targetId = :newTargetId WHERE targetId = :oldTargetId")
    suspend fun reassignTarget(oldTargetId: String, newTargetId: String)

    @Query("UPDATE pending_mutations SET attemptCount = attemptCount + 1, lastError = :error WHERE id = :id")
    suspend fun recordFailure(id: Long, error: String?)

    /** Drops one server's still-pending edits (it was removed, so they can never be sent). */
    @Query("DELETE FROM pending_mutations WHERE ${ServerScope.SQL_SERVER_OF_TARGET_ID} = :serverId")
    suspend fun deleteForServer(serverId: String)

    /** Discards every still-pending mutation, synced or not — see LocalDataRepository's doc for why callers must warn about this first. */
    @Query("DELETE FROM pending_mutations")
    suspend fun deleteAll()
}

@Dao
interface DownloadDao {
    @Query("SELECT * FROM downloads ORDER BY queuedAtEpochMs DESC")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE songId = :songId")
    suspend fun getBySongId(songId: String): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE songId = :songId")
    fun observeBySongId(songId: String): Flow<DownloadEntity?>

    /** Used by DownloadRepository.retryFailed() — every download that gave up after MAX_DOWNLOAD_ATTEMPTS, re-armed on the next app start. */
    /** Every download row of one server, whatever its state. */
    @Query("SELECT * FROM downloads WHERE ${ServerScope.SQL_SERVER_OF_SONG_ID} = :serverId")
    suspend fun getForServer(serverId: String): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE status = :status")
    suspend fun getByStatus(status: DownloadStatus): List<DownloadEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(download: DownloadEntity)

    @Query("DELETE FROM downloads WHERE songId = :songId")
    suspend fun delete(songId: String)

    @Query("DELETE FROM downloads")
    suspend fun deleteAll()
}

@Dao
interface QueueDao {
    @Query("SELECT * FROM queue_items ORDER BY position")
    fun observeQueue(): Flow<List<QueueItemEntity>>

    @Transaction
    suspend fun replaceQueue(songIds: List<String>) {
        clear()
        insertAll(songIds.mapIndexed { index, id -> QueueItemEntity(position = index, songId = id) })
    }

    /** One server's queued songs after [position] (the ones not yet played), for when the server is removed. */
    @Query("DELETE FROM queue_items WHERE position > :position AND ${ServerScope.SQL_SERVER_OF_SONG_ID} = :serverId")
    suspend fun deleteAfter(serverId: String, position: Int)

    @Query("DELETE FROM queue_items")
    suspend fun clear()

    /** How many songs are saved, for "is there a queue to show" without reading it. */
    @Query("SELECT COUNT(*) FROM queue_items")
    suspend fun count(): Int

    @Insert
    suspend fun insertAll(items: List<QueueItemEntity>)
}

/**
 * What a removed server leaves behind, deleted in one transaction: one change notification for every list, instead of one
 * per batch (a removal used to make each list re-run its whole query twenty-odd times while the next batch was writing).
 */
@Dao
interface PlayHistoryDao {
    /** One more listen to [songId] at [at]: a new row at 1, or the existing row's count plus one. */
    @Query(
        "INSERT INTO play_history (songId, playCount, lastPlayedAt) VALUES (:songId, 1, :at) " +
            "ON CONFLICT(songId) DO UPDATE SET playCount = playCount + 1, lastPlayedAt = :at",
    )
    suspend fun recordPlay(songId: String, at: Long)

    @Query("SELECT * FROM play_history WHERE songId IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<PlayHistoryEntity>

    /** [serverId]'s most listened-to songs, most played first and, among equals, the most recently heard. */
    @Query(
        "SELECT songId FROM play_history WHERE ${ServerScope.SQL_SERVER_OF_SONG_ID} = :serverId " +
            "ORDER BY playCount DESC, lastPlayedAt DESC LIMIT :limit",
    )
    suspend fun mostPlayed(serverId: String, limit: Int): List<String>

    @Query("DELETE FROM play_history")
    suspend fun deleteAll()
}

/** The phone's own music ([PhoneMusic]): reading what is there, and changing it all at once. */
@Dao
interface PhoneLibraryDao {
    @Query("SELECT * FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} = '${ServerScope.PHONE}'")
    suspend fun tracks(): List<TrackEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} = '${ServerScope.PHONE}')")
    fun observeHasSongs(): Flow<Boolean>

    @Query("SELECT * FROM albums WHERE ${ServerScope.SQL_SERVER_OF_ID} = '${ServerScope.PHONE}'")
    suspend fun albums(): List<AlbumEntity>

    @Query("SELECT * FROM artists WHERE ${ServerScope.SQL_SERVER_OF_ID} = '${ServerScope.PHONE}'")
    suspend fun artists(): List<ArtistEntity>

    @Query("SELECT * FROM downloads WHERE ${ServerScope.SQL_SERVER_OF_SONG_ID} = '${ServerScope.PHONE}'")
    suspend fun downloads(): List<DownloadEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTracks(rows: List<TrackEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAlbums(rows: List<AlbumEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertArtists(rows: List<ArtistEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDownloads(rows: List<DownloadEntity>)

    @Query("DELETE FROM tracks WHERE id IN (:ids)")
    suspend fun deleteTracks(ids: List<String>)

    @Query("DELETE FROM albums WHERE id IN (:ids)")
    suspend fun deleteAlbums(ids: List<String>)

    @Query("DELETE FROM artists WHERE id IN (:ids)")
    suspend fun deleteArtists(ids: List<String>)

    @Query("DELETE FROM downloads WHERE songId IN (:ids)")
    suspend fun deleteDownloads(ids: List<String>)

    @Query("DELETE FROM play_history WHERE songId IN (:ids)")
    suspend fun deletePlayHistory(ids: List<String>)

    @Query("DELETE FROM playlist_tracks WHERE songId IN (:ids)")
    suspend fun deletePlaylistEntries(ids: List<String>)

    @Query(
        "UPDATE playlists SET " +
            "songCount = (SELECT COUNT(*) FROM playlist_tracks WHERE playlist_tracks.playlistId = playlists.id), " +
            "durationSec = COALESCE((SELECT SUM(tracks.durationSec) FROM playlist_tracks JOIN tracks ON tracks.id = playlist_tracks.songId " +
            "WHERE playlist_tracks.playlistId = playlists.id), 0) " +
            "WHERE ${ServerScope.SQL_ID_IS_PHONE}",
    )
    suspend fun recountPhonePlaylists()

    /** One transaction, so a list never sees songs without their album or an album without its songs. Removals are chunked under SQLite's variable limit. */
    @Transaction
    suspend fun apply(plan: PhoneMusic.Plan) {
        upsertArtists(plan.artists)
        upsertAlbums(plan.albums)
        upsertTracks(plan.tracks)
        upsertDownloads(plan.downloads)
        for (ids in plan.removedTrackIds.chunked(500)) {
            deleteTracks(ids)
            deletePlayHistory(ids)
            deletePlaylistEntries(ids)
        }
        for (ids in plan.removedDownloadIds.chunked(500)) deleteDownloads(ids)
        for (ids in plan.removedAlbumIds.chunked(500)) deleteAlbums(ids)
        for (ids in plan.removedArtistIds.chunked(500)) deleteArtists(ids)
        if (plan.removedTrackIds.isNotEmpty()) recountPhonePlaylists()
    }
}

@Dao
interface ServerCleanupDao {
    /**
     * Deletes [serverId]'s library. With [keepDownloads], the songs that have a finished download stay, and so do the
     * albums and artists those songs belong to. Its playlists always go.
     */
    @Transaction
    suspend fun pruneServer(serverId: String, keepDownloads: Boolean) {
        if (keepDownloads) deleteTracksWithoutDownload(serverId) else deleteTracks(serverId)
        deleteUnusedAlbums(serverId)
        deleteUnusedArtists(serverId)
        deletePlaylistTracks(serverId)
        deletePlaylists(serverId)
        deletePlayHistoryOfGoneSongs(serverId)
        // Phone Only playlists can hold this server's songs: the ones that went with it leave those playlists too.
        deleteOrphanedPhonePlaylistTracks()
        recountPhonePlaylists()
    }

    @Query("DELETE FROM playlist_tracks WHERE ${ServerScope.SQL_PLAYLIST_ID_IS_PHONE} AND songId NOT IN (SELECT id FROM tracks)")
    suspend fun deleteOrphanedPhonePlaylistTracks()

    @Query(
        "UPDATE playlists SET " +
            "songCount = (SELECT COUNT(*) FROM playlist_tracks WHERE playlist_tracks.playlistId = playlists.id), " +
            "durationSec = COALESCE((SELECT SUM(tracks.durationSec) FROM playlist_tracks JOIN tracks ON tracks.id = playlist_tracks.songId " +
            "WHERE playlist_tracks.playlistId = playlists.id), 0) " +
            "WHERE ${ServerScope.SQL_ID_IS_PHONE}",
    )
    suspend fun recountPhonePlaylists()

    @Query("DELETE FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun deleteTracks(serverId: String)

    /** What was heard of [serverId]'s songs that are no longer held: a song kept with its download keeps its history. */
    @Query("DELETE FROM play_history WHERE ${ServerScope.SQL_SERVER_OF_SONG_ID} = :serverId AND songId NOT IN (SELECT id FROM tracks)")
    suspend fun deletePlayHistoryOfGoneSongs(serverId: String)

    @Query(
        "DELETE FROM tracks WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId AND id NOT IN " +
            "(SELECT songId FROM downloads WHERE status = 'COMPLETE' AND ${ServerScope.SQL_SERVER_OF_SONG_ID} = :serverId)",
    )
    suspend fun deleteTracksWithoutDownload(serverId: String)

    @Query("DELETE FROM albums WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId AND id NOT IN (SELECT albumId FROM tracks WHERE albumId IS NOT NULL)")
    suspend fun deleteUnusedAlbums(serverId: String)

    @Query("DELETE FROM artists WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId AND id NOT IN (SELECT artistId FROM tracks WHERE artistId IS NOT NULL)")
    suspend fun deleteUnusedArtists(serverId: String)

    @Query("DELETE FROM playlist_tracks WHERE ${ServerScope.SQL_SERVER_OF_PLAYLIST_ID} = :serverId")
    suspend fun deletePlaylistTracks(serverId: String)

    @Query("DELETE FROM playlists WHERE ${ServerScope.SQL_SERVER_OF_ID} = :serverId")
    suspend fun deletePlaylists(serverId: String)
}

/** One song in one playlist: [PlaylistDao.observeMemberships]'s row. */
data class PlaylistMembership(val playlistId: String, val songId: String)

/** One album's genre, as [AlbumDao.genreById] returns it. */
data class AlbumGenre(val id: String, val genre: String?)

/** The music-curation tables: see [com.musicplus.app.data.curation.CurationStore], which is the only caller. */
@Dao
interface CurationDao {
    @Query("SELECT * FROM analysis WHERE songId IN (:ids)")
    suspend fun analyses(ids: List<String>): List<AnalysisEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveAnalysis(row: AnalysisEntity)

    @Query("DELETE FROM analysis_failed WHERE songId = :id")
    suspend fun clearFailure(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveFailure(row: AnalysisFailedEntity)

    @Query("SELECT songId FROM analysis WHERE songId IN (:ids)")
    suspend fun analysedIds(ids: List<String>): List<String>

    @Query("SELECT songId FROM analysis_failed WHERE at >= :since AND songId IN (:ids)")
    suspend fun failedSince(since: Long, ids: List<String>): List<String>

    @Query("SELECT COUNT(*) FROM analysis")
    suspend fun analysedCount(): Int

    @Insert
    suspend fun logSkip(row: SkipEntity)

    @Query("SELECT * FROM skips WHERE songPenalty > 0 AND songId IN (:ids)")
    suspend fun penalisingSkips(ids: List<String>): List<SkipEntity>
}

/** A genre as the albums spell it, and how many albums carry it, as [AlbumDao.genreCounts] returns it. */
data class GenreCount(val genre: String, val albums: Int)
