package com.musicplus.app.data

import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Music that arrives on the phone as plain files, put there from a computer with Light's Tool Manager (the browser dashboard, over USB):
 * whatever lands in the tool's shared `music` folder becomes songs, albums and artists of the phone itself ([ServerScope.PHONE]), shown
 * next to a server's and played with no server at all.
 *
 * They are stored the way a finished download is: a row in `tracks`, `albums` and `artists` under the phone's id, and a COMPLETE row in
 * `downloads` pointing at the file. Everything that already knows what to do with a downloaded song (playing offline, the "on this phone"
 * marks, greying, favorites kept on the phone, play history) therefore works on them unchanged. The file stays where the dashboard put it:
 * it is the person's file, and the dashboard shows and removes it.
 *
 * [scan] makes the rows match the folder: new files are read (tags and length) and added, files that went are dropped with everything
 * that pointed at them, and files already known are left alone without being opened again, so a scan at every start stays cheap.
 */
class PhoneMusic(
    private val root: File,
    private val dao: PhoneLibraryDao,
    private val tags: TagReader,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Mutex()

    /** What a scan changed, for the log. */
    data class Result(val songs: Int, val added: Int, val removed: Int)

    suspend fun scan(): Result = lock.withLock {
        withContext(Dispatchers.IO) {
            val files = root.walkTopDown().filter { it.isFile && isAudio(it) }.toList()
            val existing = Existing(dao.tracks(), dao.albums(), dao.artists(), dao.downloads())
            val known = existing.tracks.mapTo(HashSet()) { it.id }
            val found = files.mapNotNull { file ->
                val id = idOf(root, file)
                if (id in known) return@mapNotNull Found(id, file.path, null)
                // An unreadable file is not audio the phone can play (a renamed document, a half-copied file): skipped, and tried again at the next scan.
                tags.read(file)?.let { Found(id, file.path, it) }
            }
            val plan = plan(existing, found, nowMs())
            if (!plan.isEmpty) dao.apply(plan)
            Result(found.size, plan.tracks.size, plan.removedTrackIds.size)
        }
    }

    /** How many songs the folder holds and how much room they take, for what a clear is about to delete. */
    data class Summary(val songs: Int, val bytes: Long)

    suspend fun summary(): Summary = withContext(Dispatchers.IO) {
        val audio = root.walkTopDown().filter { it.isFile && isAudio(it) }.toList()
        Summary(audio.size, audio.sumOf { it.length() })
    }

    /**
     * Deletes everything in the folder (the folder itself stays, since the dashboard's file browser points at it): the songs the person
     * transferred, and whatever sat beside them. Under the scan's lock so a scan cannot read the folder half-emptied. The library rows
     * are not touched here: whoever clears the files clears those too.
     */
    suspend fun deleteFiles() = lock.withLock {
        withContext(Dispatchers.IO) { root.listFiles()?.forEach { it.deleteRecursively() } }
        Unit
    }

    /** Tags and length of one file, or null when it cannot be read as audio. */
    fun interface TagReader {
        fun read(file: File): FileTags?
    }

    companion object {
        val AUDIO_EXTENSIONS = setOf("mp3", "flac", "ogg", "oga", "opus", "m4a", "aac", "wav")

        const val UNKNOWN_ARTIST = "Unknown Artist"
        const val UNKNOWN_ALBUM = "Unknown Album"

        fun isAudio(file: File) = !file.name.startsWith(".") && file.extension.lowercase() in AUDIO_EXTENSIONS

        /**
         * The song's id: from where the file is and what it is (size and modification time), so the same file keeps its id (and its
         * favorite and its play history) from scan to scan, and a file replaced by another under the same name is a new song.
         */
        fun idOf(root: File, file: File): String {
            val relative = file.relativeTo(root).path.replace(File.separatorChar, '/')
            return ServerScope.scope(ServerScope.PHONE, "s-" + hash("$relative|${file.length()}|${file.lastModified()}"))
        }

        private fun artistId(name: String) = ServerScope.scope(ServerScope.PHONE, "ar-" + hash(name.trim().lowercase()))

        private fun albumId(artist: String, album: String) =
            ServerScope.scope(ServerScope.PHONE, "al-" + hash(artist.trim().lowercase() + "|" + album.trim().lowercase()))

        private fun hash(text: String): String =
            MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(20)

        /**
         * Pure: what has to change in [existing] for [found] (every audio file now in the folder; its tags only when it is new) to be what the
         * library shows. Rows that would not change are left out, so a scan that finds nothing new writes nothing and wakes no list.
         */
        fun plan(existing: Existing, found: List<Found>, nowMs: Long): Plan {
            val oldTracks = existing.tracks.associateBy { it.id }
            val oldAlbums = existing.albums.associateBy { it.id }
            val oldArtists = existing.artists.associateBy { it.id }
            val oldDownloads = existing.downloads.associateBy { it.songId }

            // Each new album's details, from the first new song of it.
            class AlbumInfo(val name: String, val artist: String, val year: Int?, val genre: String?)
            val infoOf = HashMap<String, AlbumInfo>()
            val tracks = ArrayList<TrackEntity>(found.size)
            val newTracks = ArrayList<TrackEntity>()
            for (item in found) {
                val old = oldTracks[item.id]
                if (old != null) {
                    tracks += old
                    continue
                }
                val t = item.tags ?: continue
                val artist = t.artist?.takeIf { it.isNotBlank() } ?: UNKNOWN_ARTIST
                val albumArtist = t.albumArtist?.takeIf { it.isNotBlank() } ?: artist
                val album = t.album?.takeIf { it.isNotBlank() } ?: UNKNOWN_ALBUM
                val albumKey = albumId(albumArtist, album)
                infoOf.getOrPut(albumKey) { AlbumInfo(album, albumArtist, t.year, t.genre) }
                val entity = TrackEntity(
                    id = item.id,
                    title = t.title?.takeIf { it.isNotBlank() } ?: File(item.path).nameWithoutExtension,
                    albumId = albumKey,
                    albumName = album,
                    artistId = artistId(artist),
                    artistName = artist,
                    trackNumber = t.trackNumber,
                    durationSec = t.durationSec,
                    coverArtId = if (t.hasArt) item.id else null,
                    suffix = File(item.path).extension.lowercase(),
                    starred = false,
                )
                tracks += entity
                newTracks += entity
            }

            val albums = LinkedHashMap<String, AlbumEntity>()
            for ((albumId, group) in tracks.groupBy { it.albumId }) {
                albumId ?: continue
                val old = oldAlbums[albumId]
                val info = infoOf[albumId]
                val first = group.first()
                val artist = old?.artistName ?: info?.artist ?: first.artistName ?: UNKNOWN_ARTIST
                albums[albumId] = AlbumEntity(
                    id = albumId,
                    name = old?.name ?: info?.name ?: first.albumName ?: UNKNOWN_ALBUM,
                    artistId = old?.artistId ?: artistId(artist),
                    artistName = artist,
                    coverArtId = old?.coverArtId ?: group.firstNotNullOfOrNull { it.coverArtId },
                    songCount = group.size,
                    durationSec = group.sumOf { it.durationSec },
                    year = old?.year ?: info?.year,
                    genre = old?.genre ?: info?.genre,
                    starred = old?.starred ?: false,
                )
            }

            val artists = LinkedHashMap<String, ArtistEntity>()
            val names = HashMap<String, String>()
            tracks.forEach { t -> if (t.artistId != null && t.artistName != null) names.putIfAbsent(t.artistId, t.artistName) }
            albums.values.forEach { a -> if (a.artistId != null && a.artistName != null) names.putIfAbsent(a.artistId, a.artistName) }
            val albumCounts = albums.values.groupingBy { it.artistId }.eachCount()
            for ((id, name) in names) {
                val old = oldArtists[id]
                artists[id] = ArtistEntity(id, old?.name ?: name, old?.coverArtId, albumCounts[id] ?: 0, old?.starred ?: false)
            }

            val downloads = found.mapNotNull { item ->
                if (item.id !in tracks.mapTo(HashSet()) { it.id }) return@mapNotNull null
                val old = oldDownloads[item.id]
                if (old != null && old.status == DownloadStatus.COMPLETE && old.localFilePath == item.path) null
                else DownloadEntity(item.id, item.path, DownloadStatus.COMPLETE, nowMs, nowMs)
            }

            val keptTrackIds = tracks.mapTo(HashSet()) { it.id }
            return Plan(
                tracks = newTracks,
                albums = albums.values.filter { oldAlbums[it.id] != it },
                artists = artists.values.filter { oldArtists[it.id] != it },
                downloads = downloads,
                removedTrackIds = existing.tracks.map { it.id }.filter { it !in keptTrackIds },
                removedAlbumIds = existing.albums.map { it.id }.filter { it !in albums },
                removedArtistIds = existing.artists.map { it.id }.filter { it !in artists },
                removedDownloadIds = existing.downloads.map { it.songId }.filter { it !in keptTrackIds },
            )
        }
    }

    /** One audio file in the folder. [tags] is null for a file already known, which is not opened again. */
    class Found(val id: String, val path: String, val tags: FileTags?)

    data class Existing(val tracks: List<TrackEntity>, val albums: List<AlbumEntity>, val artists: List<ArtistEntity>, val downloads: List<DownloadEntity>)

    class Plan(
        val tracks: List<TrackEntity>,
        val albums: List<AlbumEntity>,
        val artists: List<ArtistEntity>,
        val downloads: List<DownloadEntity>,
        val removedTrackIds: List<String>,
        val removedAlbumIds: List<String>,
        val removedArtistIds: List<String>,
        val removedDownloadIds: List<String>,
    ) {
        val isEmpty: Boolean
            get() = listOf(tracks, albums, artists, downloads, removedTrackIds, removedAlbumIds, removedArtistIds, removedDownloadIds).all { it.isEmpty() }
    }
}

/** The tool's shared folder for music, under its files directory: [TOOL_MANAGER_MUSIC_PATH] inside the folder the SDK's file share serves to the Tool Manager. */
const val PHONE_MUSIC_DIR = "shared/musicplus"
const val TOOL_MANAGER_MUSIC_PATH = "musicplus"

/** What a file says about itself. [hasArt]: it carries an embedded picture (the only art a file can have here; a `cover.jpg` beside it is not read). */
data class FileTags(
    val title: String?,
    val artist: String?,
    val albumArtist: String?,
    val album: String?,
    val trackNumber: Int?,
    val durationSec: Int,
    val year: Int?,
    val genre: String?,
    val hasArt: Boolean,
)

/** Reads tags with Android's own retriever, the same one [AudioLength] already uses for a file's length. */
object RetrieverTagReader : PhoneMusic.TagReader {
    override fun read(file: File): FileTags? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            fun meta(key: Int) = retriever.extractMetadata(key)?.trim()?.takeIf { it.isNotEmpty() }
            val ms = meta(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return null
            FileTags(
                title = meta(MediaMetadataRetriever.METADATA_KEY_TITLE),
                artist = meta(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                albumArtist = meta(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                album = meta(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                // "3" or "3/12".
                trackNumber = meta(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)?.substringBefore('/')?.trim()?.toIntOrNull(),
                durationSec = ((ms + 500) / 1000).toInt(),
                year = meta(MediaMetadataRetriever.METADATA_KEY_YEAR)?.take(4)?.toIntOrNull(),
                genre = meta(MediaMetadataRetriever.METADATA_KEY_GENRE),
                hasArt = retriever.embeddedPicture != null,
            )
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}

/** The embedded picture of a phone song, as the art cache's source for the cover-art ids [PhoneMusic] hands out (a phone song's own id). */
class PhoneArtSource(private val downloads: DownloadDao) : CoverArtSource {
    override suspend fun coverArtBytes(coverArtId: String, size: Int): ByteArray = withContext(Dispatchers.IO) {
        val path = downloads.getBySongId(coverArtId)?.localFilePath ?: throw IllegalStateException("no such file")
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(path)
            retriever.embeddedPicture ?: throw IllegalStateException("no embedded picture")
        } finally {
            runCatching { retriever.release() }
        }
    }
}

/** Lets the entry point's Tool Manager callback reach the running app's [PhoneMusic], which only exists once the app's graph has been built. */
object PhoneMusicHub {
    @Volatile var current: PhoneMusic? = null

    /** Files were added or removed from the dashboard. Without a running graph there is nothing to do: the next start scans anyway. */
    suspend fun filesChanged() {
        current?.scan()
    }
}
