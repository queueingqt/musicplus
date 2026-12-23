package com.musicplus.app.data.playback

import com.musicplus.app.Track
import com.musicplus.app.data.AppLogger
import com.musicplus.app.data.FetchGate
import com.musicplus.app.data.ServerScope
import com.musicplus.app.data.playerCanFetch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException

/** The two things the app asks of a server to have a song played: a URL the player can fetch, and the same bytes through the app's own client. */
interface SongStreams {
    /** Direct playback URL, fully authenticated, transcoded to [maxBitRateKbps] when given. Only safe to hand to the player where [playerCanFetch] says so. */
    fun streamUrl(songId: String, maxBitRateKbps: Int? = null): String

    /** Same content as [streamUrl], streamed to [destination] through the app's own HTTP client: the download-then-play path and the capped-quality download path. */
    suspend fun streamToFile(songId: String, destination: File, maxBitRateKbps: Int? = null, lease: FetchGate.Lease? = null)
}

/** What the player is handed for one song, and what that means for the person listening to it. */
sealed interface SongSource {
    /** Whether the player can seek in it. */
    val seekable: Boolean

    /**
     * A finished file: a download, a copy kept from playing it before, one fetched just now, or, for a song that cannot be played, a
     * copy at another quality or a path that never exists (see [StreamCache.placeholder]).
     */
    data class OnPhone(val file: File, val lowQuality: Boolean = false) : SongSource {
        override val seekable get() = true
    }

    /**
     * The player fetches [url] itself, so audio starts at once. A transcode has no length until it has been read to the end, so the
     * player cannot seek in it; an original file is served whole, with a length.
     */
    data class Streamed(val url: String, val transcoded: Boolean) : SongSource {
        override val seekable get() = !transcoded
    }
}

/** What the queue needs to know to hand songs to the player; [TrackSources] is the real one, a test supplies its own. */
interface SongSources {
    /** The song a play starts from. */
    suspend fun resolveStart(track: Track): SongSource

    /**
     * The song's file at the quality the connection calls for, fetched quietly in the background: a play that had to start from a
     * low-quality copy leaves the real one on the phone for the next time. Nothing to do for a source with nothing to fetch.
     */
    suspend fun fetchFullQuality(track: Track) {}

    /** Every song of [tracks] (one is playing at [current]), or null when [stillWanted] turned false. See [TrackSources.resolveQueue]. */
    suspend fun resolveQueue(tracks: List<Track>, current: Int, stillWanted: () -> Boolean = { true }): List<SongSource>?

    /**
     * As [resolveQueue], but each song is passed to [onEach] (with its index) as soon as it is ready, in order, instead of all together
     * when the slowest has arrived: the first can be played while the rest are still being fetched. Returns early when [stillWanted] turns false.
     * The default waits for all of them, which is all a source with nothing to fetch needs.
     *
     * A song that cannot be got (its download stalled or failed) goes to [onFailed] with its index, in order like the others, and the
     * rest carry on: one stalled download must not throw away the songs that arrived. The default rethrows, which is the old
     * all-or-nothing behaviour for a source that cannot tell which song failed.
     */
    suspend fun resolveQueueEach(
        tracks: List<Track>,
        current: Int,
        stillWanted: () -> Boolean = { true },
        onFailed: suspend (Int, Throwable) -> Unit = { _, e -> throw e },
        onEach: suspend (Int, SongSource) -> Unit,
    ) {
        val all = resolveQueue(tracks, current, stillWanted) ?: return
        all.forEachIndexed { index, source -> onEach(index, source) }
    }
}

/**
 * Decides what the player is given for a song: the one place that knows the phone's copies, the server's state, the connection and
 * the quality being asked for, and therefore the only one that can say "file or stream, and can it seek".
 *
 * The policy, the same for every server and both URL schemes:
 * - a download whose file is really there plays from it, whatever state its server is in;
 * - a song whose server is off or unreachable plays from any copy the cache has, or from a stand-in that errors so the queue skips
 *   it, rather than stalling the whole queue build on a fetch that cannot succeed;
 * - a song already in the cache plays from it, so a replay starts at once and works offline;
 * - a song that is not cached is **streamed** when the player can fetch its URL and it is the one being started ([resolveStart]) or
 *   lies beyond the songs worth fetching ahead ([resolveQueue]), and otherwise **fetched** into the cache first.
 * A streamed song's file is still fetched by the caller's hand-over (see PlayQueue's hand-over), which is what makes
 * it seekable and keeps it for next time.
 *
 * The quality cap, the connection and [canStream] are each read once per call, so every song of one queue is decided against the same
 * answers. Before this, the decision was made in `toAudioItem` and re-derived, against connectivity read at a different instant, in
 * `play`, `noteStreams` and `prefetchRange` (#59).
 */
class TrackSources(
    private val cache: StreamCache,
    /**
     * The api for the server that owns the song. A queue can hold songs from more than one server (one saved before a server switch
     * keeps playing from the server it came from), so this is per song, not per queue. Null when that server was removed: its
     * downloaded songs still play, from their files, and only a song that has to be streamed or fetched needs the api.
     */
    private val apiFor: suspend (Track) -> SongStreams?,
    private val serverUsable: (serverId: String?) -> Boolean,
    /** How urgently a song is wanted right now, or null when it is not in the queue at all. Read by [FetchGate] as it schedules. */
    private val priorityOf: (songId: String) -> FetchGate.Priority?,
    /** The bitrate cap for the connection in use right now; null asks for the original. */
    private val streamKbps: suspend () -> Int?,
    private val onWifi: () -> Boolean,
    /** Whether the player itself may fetch this URL. Asked of the platform (see [playerCanFetch]); a parameter so it can be answered in a test. */
    private val canStream: (url: String) -> Boolean = ::playerCanFetch,
    /** How long a start on Wi-Fi waits for the song's own file before streaming it; a parameter so a test need not wait seconds. */
    private val fileFirstWaitMs: Long = FILE_FIRST_WAIT_MS,
    /** How long a start waits for a small low-quality copy of the song, when its own file was not there in time, before it streams; 0 turns it off. */
    private val lowStartWaitMs: Long = LOW_START_WAIT_MS,
    private val lowStartKbps: Int = LOW_START_KBPS,
    /** The quality downloads are made at; null is the original. Used to fetch an old Opus download again. */
    private val downloadKbps: suspend () -> Int? = { null },
) : SongSources {
    /**
     * The song a play starts from: fetched at the top priority, or streamed when it is not cached, so audio begins at once.
     *
     * A transcoded stream has no length, so it cannot seek, and putting the song on its file once that lands means swapping the
     * source under it: about a second of silence on the phone, whatever the app does around it. So on Wi-Fi, where a song's file is
     * usually on the phone within seconds, the start waits up to [FILE_FIRST_WAIT_MS] for the file and plays from it: seekable from
     * the first second and never swapped. If it is not there in time (a slow link, a long song) the stream starts as before and the
     * swap stays the fallback. Off Wi-Fi the wait is not worth it: a cellular fetch took a minute on the phone.
     */
    override suspend fun resolveStart(track: Track): SongSource {
        val kbps = streamKbps()
        if (onWifi()) {
            val file = withTimeoutOrNull(fileFirstWaitMs) { resolve(track, kbps, streamIfUncached = false, starting = true) { FetchGate.Priority.NOW_PLAYING } }
            if (file != null) return file
            AppLogger.d(TAG, "resolveStart(${track.id}): its file was not on the phone within $fileFirstWaitMs ms")
        }
        val first = resolve(track, kbps, streamIfUncached = true, starting = true) { FetchGate.Priority.NOW_PLAYING }
        if (first !is SongSource.Streamed) return first
        return lowQualityStart(track, kbps) ?: first
    }

    /**
     * What stands in for the stream: a small, low-bitrate copy of the whole song, fetched in full first. It has a length, so it seeks,
     * and it is a file like any other, so the song plays to its end from it and is never swapped (the swap of a stream onto its file
     * is a second or two of silence). The cost is the song's quality for this one play, and a start that waits for a small file
     * instead of beginning at once; past [lowStartWaitMs] the stream starts as before. Null when it is off, when the song is
     * already asked for at or below that bitrate, or when the small file did not arrive in time.
     */
    private suspend fun lowQualityStart(track: Track, kbps: Int?): SongSource.OnPhone? {
        if (lowStartWaitMs <= 0L || (kbps != null && kbps <= lowStartKbps)) return null
        val file = withTimeoutOrNull(lowStartWaitMs) {
            resolve(track, lowStartKbps, streamIfUncached = false) { FetchGate.Priority.NOW_PLAYING }
        } as? SongSource.OnPhone
        if (file == null) {
            AppLogger.d(TAG, "resolveStart(${track.id}): no ${lowStartKbps} kbps copy within $lowStartWaitMs ms, streaming it")
            return null
        }
        AppLogger.d(TAG, "resolveStart(${track.id}): playing from a ${lowStartKbps} kbps copy; the real one is fetched for next time")
        return file.copy(lowQuality = true)
    }

    override suspend fun fetchFullQuality(track: Track) {
        val kbps = streamKbps()
        try {
            resolve(track, kbps, streamIfUncached = false) { FetchGate.Priority.UP_NEXT }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.d(TAG, "fetchFullQuality(${track.id}): $e")
        }
    }

    /**
     * Every song of [tracks], with the one playing at [current]. Whatever is not cached and is worth fetching ahead is fetched
     * concurrently (in the order [FetchGate] serves them, and only as many at a time as the connection can take); the rest is
     * handed over to stream. Null when [stillWanted] turned false, i.e. a newer play superseded this one. Any song failing fails the
     * whole call.
     *
     * Worth fetching ahead: on Wi-Fi every song. Off Wi-Fi only the playing song and the next [UP_NEXT_COUNT]: a whole queue is far
     * more than a cellular link can fetch in the time the playing song lasts (about 160 s for seven songs at 0.22 MB/s on the phone,
     * so the player had nothing after the first one), and fetches running beside a streaming song starve it.
     */
    override suspend fun resolveQueue(tracks: List<Track>, current: Int, stillWanted: () -> Boolean): List<SongSource>? {
        val kbps = streamKbps()
        val fetchAhead = if (onWifi()) tracks.indices else current..(current + UP_NEXT_COUNT)
        val sources = arrayOfNulls<SongSource>(tracks.size)
        coroutineScope {
            for (index in tracks.indices) {
                launch {
                    if (!stillWanted()) return@launch
                    val track = tracks[index]
                    sources[index] = resolve(track, kbps, streamIfUncached = index !in fetchAhead) { priorityOf(track.id) ?: FetchGate.Priority.QUEUE }
                }
            }
        }
        if (!stillWanted()) return null
        return sources.map { it!! }
    }

    override suspend fun resolveQueueEach(
        tracks: List<Track>,
        current: Int,
        stillWanted: () -> Boolean,
        onFailed: suspend (Int, Throwable) -> Unit,
        onEach: suspend (Int, SongSource) -> Unit,
    ) {
        val kbps = streamKbps()
        val fetchAhead = if (onWifi()) tracks.indices else current..(current + UP_NEXT_COUNT)
        coroutineScope {
            // All are fetched at once, as in resolveQueue; they are handed over in order, each when it and the ones before it are ready.
            val pending = tracks.indices.map { index ->
                async {
                    if (!stillWanted()) return@async null
                    val track = tracks[index]
                    // A failure is a result, not an exception: an exception out of one async would cancel its siblings, which are the
                    // songs that are still arriving.
                    try {
                        Result.success(resolve(track, kbps, streamIfUncached = index !in fetchAhead) { priorityOf(track.id) ?: FetchGate.Priority.QUEUE })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
            }
            try {
                for (index in tracks.indices) {
                    val result = pending[index].await() ?: return@coroutineScope
                    if (!stillWanted()) return@coroutineScope
                    result.fold({ onEach(index, it) }, { onFailed(index, it) })
                }
            } finally {
                pending.forEach { it.cancel() }
            }
        }
    }

    private suspend fun resolve(
        track: Track,
        kbps: Int?,
        streamIfUncached: Boolean,
        /** This is the song a play starts from: nothing is reading its file yet, and it must not wait for a better one. */
        starting: Boolean = false,
        rank: () -> FetchGate.Priority,
    ): SongSource {
        val id = track.id
        // The queue keeps the Track it was built (or restored) with, so a download removed afterwards leaves localFilePath pointing at
        // a file that is gone; jumping back to that song then failed with ERROR_CODE_IO_FILE_NOT_FOUND (seen on the phone,
        // 2026-09-19). Trust the path only while the file is really there.
        val downloaded = track.localFilePath?.let { File(it) }?.takeIf { it.isFile }
        val source = when {
            downloaded != null -> {
                if (serverUsable(ServerScope.serverOf(id)) && cache.isOldTranscode(downloaded)) {
                    renewIfOld(downloaded, track, downloadKbps() ?: RENEW_KBPS, starting, fetchAhead = !streamIfUncached, rank)
                }
                SongSource.OnPhone(downloaded)
            }
            !serverUsable(ServerScope.serverOf(id)) -> SongSource.OnPhone(cache.anyCopy(id) ?: cache.placeholder(id))
            else -> {
                val api = apiFor(track) ?: throw IOException("the server for \"${track.title}\" is not set up")
                if (kbps != null) renewIfOld(cache.file(id, kbps), track, kbps, starting, fetchAhead = !streamIfUncached, rank)
                val url = if (streamIfUncached && !cache.has(id, kbps)) api.streamUrl(id, kbps).takeIf(canStream) else null
                if (url != null) {
                    AppLogger.d(TAG, "resolve($id): not cached, streaming it")
                    SongSource.Streamed(url, transcoded = kbps != null)
                } else {
                    SongSource.OnPhone(cache.fetch(id, kbps, rank, track.durationSec) { part, lease -> api.streamToFile(id, part, kbps, lease) })
                }
            }
        }
        AppLogger.d(TAG, "resolve($id): ${source.describe()} (downloaded=${downloaded != null}, serverUsable=${serverUsable(ServerScope.serverOf(id))})")
        return source
    }

    /**
     * Replaces an Opus copy from before MP3 was asked for (see [StreamCache.isOldTranscode]). The playing song keeps the old one this
     * time and gets the new one at its next play; a song fetched ahead is replaced before its turn; one too far ahead to be worth
     * the data is left. Never fails the play.
     */
    private suspend fun renewIfOld(file: File, track: Track, kbps: Int, starting: Boolean, fetchAhead: Boolean, rank: () -> FetchGate.Priority) {
        if (!cache.isOldTranscode(file)) return
        val playing = starting || rank() == FetchGate.Priority.NOW_PLAYING
        // A replacement fetched earlier goes in now, unless the file may be open in the player.
        if (starting || !playing) cache.promote(file)
        if (!cache.isOldTranscode(file) || !(playing || fetchAhead)) return
        try {
            val api = apiFor(track) ?: return
            val download: suspend (File, FetchGate.Lease) -> Unit = { part, lease -> api.streamToFile(track.id, part, kbps, lease) }
            if (playing) {
                cache.renewLater(file, track.id, track.durationSec, download)
            } else {
                cache.renew(file, track.id, rank, track.durationSec, download)
                cache.promote(file)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.d(TAG, "renew(${track.id}): $e")
        }
    }

    private fun SongSource.describe() = when (this) {
        is SongSource.OnPhone -> "OnPhone ${file.name}"
        is SongSource.Streamed -> "Streamed (${if (transcoded) "transcoded, not seekable" else "original"})"
    }

    companion object {
        private const val TAG = "TrackSources"

        /** How many songs after the playing one count as "up next": fetched ahead off Wi-Fi, and served next by [FetchGate]. */
        const val UP_NEXT_COUNT = 3

        /** How long a play on Wi-Fi waits for the song's own file before streaming it (see [resolveStart]). */
        const val FILE_FIRST_WAIT_MS = 5_000L

        /** How long a start waits for the small low-quality copy before streaming (see [lowQualityStart]). Off: it starts later than the stream does, so the stream is played whole. */
        const val LOW_START_WAIT_MS = 0L

        /** The bitrate of that copy: small enough to arrive in seconds on a weak link, good enough to listen to. */
        const val LOW_START_KBPS = 64

        /** The quality an old Opus download is fetched again at when downloads are now set to the original. */
        const val RENEW_KBPS = 320
    }
}
