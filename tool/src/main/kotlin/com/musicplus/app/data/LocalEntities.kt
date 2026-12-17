package com.musicplus.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Local cache of the server's ID3 library (artists/albums/tracks), plus what's
 * favorited, downloaded, and queued. IDs are scoped (`<serverId>:<the server's own id>`, see
 * [ServerScope]), which is what the [MusicApi] adapters hand back, so cache rows can be upserted
 * directly from API responses without id translation.
 */

@Entity(tableName = "artists")
data class ArtistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val coverArtId: String?,
    val albumCount: Int,
    val starred: Boolean,
)

@Entity(tableName = "albums")
data class AlbumEntity(
    @PrimaryKey val id: String,
    val name: String,
    val artistId: String?,
    val artistName: String?,
    val coverArtId: String?,
    val songCount: Int,
    val durationSec: Int,
    val year: Int?,
    val genre: String?,
    val starred: Boolean,
)

@Entity(tableName = "tracks")
data class TrackEntity(
    @PrimaryKey val id: String,
    val title: String,
    val albumId: String?,
    val albumName: String?,
    val artistId: String?,
    val artistName: String?,
    val trackNumber: Int?,
    val durationSec: Int,
    val coverArtId: String?,
    val suffix: String?,
    val starred: Boolean,
)

@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val songCount: Int,
    val durationSec: Int,
)

/**
 * Membership + ordering join table — [position] is zero-based (matches `getPlaylist`'s
 * `entry` order, and `SubsonicApi.removeSongFromPlaylist`'s `songIndexToRemove`).
 * PK is (playlistId, position) rather than a surrogate id so a full re-sync
 * (`PlaylistRepository.refreshPlaylistDetail`) can upsert the whole ordered list in
 * one shot via `REPLACE`, same as the other cache tables here.
 */
@Entity(tableName = "playlist_tracks", primaryKeys = ["playlistId", "position"])
data class PlaylistTrackEntity(
    val playlistId: String,
    val position: Int,
    val songId: String,
)

/**
 * DOWNLOADING is a display state only: the download job keeps a row QUEUED while it runs (and the id-scope migration still maps an old
 * DOWNLOADING row to FAILED). The screens treat both as "in progress".
 */
enum class DownloadStatus { QUEUED, DOWNLOADING, COMPLETE, FAILED }

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val songId: String,
    val localFilePath: String?,
    val status: DownloadStatus,
    val queuedAtEpochMs: Long,
    val completedAtEpochMs: Long?,
    // How many times downloadTrack has tried and failed this song since it was
    // last (re-)queued — see DownloadRepository's MAX_DOWNLOAD_ATTEMPTS. Reset
    // to 0 on every fresh enqueue (manual retry, or the app-start retryFailed()
    // sweep), same convention PendingMutationEntity.attemptCount already uses.
    val attemptCount: Int = 0,
)

/**
 * How much, and how lately, a song has been listened to: one row per song, bumped each time a listen counts (a song heard for a
 * real while, see ListenTracker, so one skipped after a few seconds is not a play). Endless play reads it both ways: [playCount] as
 * the song's popularity and [lastPlayedAt] (epoch ms) to hold a song back that was just heard. [songId] is the scoped id.
 */
@Entity(tableName = "play_history")
data class PlayHistoryEntity(
    @PrimaryKey val songId: String,
    val playCount: Int,
    val lastPlayedAt: Long,
)

/** The persisted "now playing" queue, so it survives process death / a restart. */
@Entity(tableName = "queue_items")
data class QueueItemEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val position: Int,
    val songId: String,
)

/**
 * A server write that was attempted and failed (offline, or a transient server
 * error), waiting to be replayed — see [SyncQueueRepository]. [type] is a
 * [PendingMutationType] name; [payloadJson] is that type's own small
 * `@Serializable` payload (everything the type needs beyond [targetId]).
 * [targetId] is always "the thing this mutation is about" — a track/album/
 * artist id for a favorite toggle, a playlist id for everything else — kept as
 * its own indexed column (not buried in the JSON) so it's directly queryable:
 * driving a per-item "still syncing" UI indicator, and letting every other
 * still-pending mutation against a given playlist be found/dropped/remapped
 * in one query (see deleting or offline-creating a playlist).
 */
@Entity(tableName = "pending_mutations")
data class PendingMutationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: String,
    val targetId: String,
    val payloadJson: String,
    val createdAtEpochMs: Long,
    val attemptCount: Int = 0,
    val lastError: String? = null,
)

/** What the audio of one song measured (see data/curation): loudness and the three energy features. [songId] is the scoped id. */
@Entity(tableName = "analysis")
data class AnalysisEntity(
    @PrimaryKey val songId: String,
    val lufs: Double,
    val onset: Double,
    val centroid: Double,
    val crest: Double,
    val analyzedAt: Long,
    /** "whole" or "12x5s": how much of the song was read. */
    val method: String,
)

/** A song the analyzer could not read, and when: retried after a while, not every run. */
@Entity(tableName = "analysis_failed")
data class AnalysisFailedEntity(
    @PrimaryKey val songId: String,
    val at: Long,
    val reason: String,
)

/** One logged skip with the inputs it was judged on and the reading made from it (see data/curation/SkipInference). */
@Entity(tableName = "skips", indices = [Index("songId")])
data class SkipEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val songId: String,
    val at: Long,
    val heardMs: Long,
    val durationMs: Long,
    val byEndless: Boolean,
    val energyStep: Double?,
    val familyCost: Double?,
    val hoursSinceHeard: Double?,
    val inARow: Int,
    val weight: Double,
    val songPenalty: Double,
    val moodPenalty: Double,
    val acted: Boolean,
)
