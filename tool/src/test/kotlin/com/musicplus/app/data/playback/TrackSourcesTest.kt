package com.musicplus.app.data.playback

import com.musicplus.app.Track
import com.musicplus.app.data.FetchGate
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackSourcesTest {
    private val root: File = Files.createTempDirectory("tracksources-test").toFile()
    private val cache = StreamCache(File(root, "streamcache"), FetchGate({ true }), listingTtlMs = 0)

    /** The server, as far as a song's source is concerned: it hands out URLs and writes files, and remembers being asked. */
    private class FakeStreams(
        private val scheme: String = "https",
        private val fetchTakesMs: Long = 0,
        /** Overrides [fetchTakesMs] for a bitrate, to make the full copy slow and the small one quick. */
        private val fetchTakesMsAt: Map<Int?, Long> = emptyMap(),
    ) : SongStreams {
        val fetched = CopyOnWriteArrayList<String>()
        val fetchedAt = CopyOnWriteArrayList<Int?>()
        override fun streamUrl(songId: String, maxBitRateKbps: Int?) = "$scheme://server/stream?id=$songId&kbps=$maxBitRateKbps"
        override suspend fun streamToFile(songId: String, destination: File, maxBitRateKbps: Int?, lease: FetchGate.Lease?) {
            fetched += songId
            fetchedAt += maxBitRateKbps
            kotlinx.coroutines.delay(fetchTakesMsAt[maxBitRateKbps] ?: fetchTakesMs)
            destination.writeBytes(ByteArray(8))
        }
    }

    private var api: SongStreams? = FakeStreams()
    private var serverUsable = true
    private var kbps: Int? = 192
    private var wifi = true
    private var playerCanFetch = true
    private var kbpsAsked = 0

    private val sources = TrackSources(
        cache = cache,
        apiFor = { api },
        serverUsable = { serverUsable },
        priorityOf = { null },
        streamKbps = { kbpsAsked++; kbps },
        onWifi = { wifi },
        canStream = { playerCanFetch },
        fileFirstWaitMs = 100,
        lowStartWaitMs = 0, // off here; the tests of it build their own
    )

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun track(id: String, localFilePath: String? = null) = Track(
        id = "srv:$id", title = id, albumId = null, albumName = null, artistId = null, artistName = null, trackNumber = null,
        durationSec = 100, coverArtId = null, isFavorite = false, downloadStatus = null, localFilePath = localFilePath,
    )

    private val fetched get() = (api as FakeStreams).fetched.toList()

    private fun cachedAlready(id: String, kbps: Int? = this.kbps): File {
        val file = cache.file("srv:$id", kbps)
        file.parentFile.mkdirs()
        file.writeBytes(ByteArray(8))
        cache.refreshListingNow()
        return file
    }

    // ---- the song being started ----

    @Test
    fun aDownloadThatIsThereIsPlayedFromItWhateverTheServerIsDoing() = runBlocking<Unit> {
        val download = File(root, "song.flac").apply { writeBytes(ByteArray(8)) }
        serverUsable = false
        val source = sources.resolveStart(track("a", localFilePath = download.path))
        assertEquals(SongSource.OnPhone(download), source)
        assertEquals(emptyList(), fetched)
    }

    @Test
    fun aDownloadWhoseFileIsGoneIsTreatedAsNotDownloaded() = runBlocking<Unit> {
        wifi = false
        val source = sources.resolveStart(track("a", localFilePath = File(root, "removed.flac").path))
        assertIs<SongSource.Streamed>(source)
    }

    /** On Wi-Fi the file is usually there in seconds: the start waits for it, so the song is seekable from the first second and never swapped. */
    @Test
    fun onWifiTheStartPlaysFromTheSongsOwnFileWhenItArrivesInTime() = runBlocking<Unit> {
        val source = sources.resolveStart(track("a"))
        assertEquals(SongSource.OnPhone(cache.file("srv:a", 192)), source)
        assertTrue(source.seekable)
        assertEquals(listOf("srv:a"), fetched)
    }

    @Test
    fun onWifiASlowFileFallsBackToStreamingSoAudioStillStarts() = runBlocking<Unit> {
        api = FakeStreams(fetchTakesMs = 5_000)
        val source = sources.resolveStart(track("a"))
        assertIs<SongSource.Streamed>(source)
        assertFalse(source.seekable)
    }

    @Test
    fun anUncachedSongIsStreamedSoAudioStartsAtOnceAndItsFileIsNotFetchedHere() = runBlocking<Unit> {
        wifi = false // off Wi-Fi a cellular fetch can take a minute: nothing waits for it
        val source = sources.resolveStart(track("a"))
        assertEquals(SongSource.Streamed("https://server/stream?id=srv:a&kbps=192", transcoded = true), source)
        assertEquals(emptyList(), fetched)
    }

    @Test
    fun aTranscodedStreamCannotSeekButAnOriginalOneCan() = runBlocking<Unit> {
        wifi = false
        assertFalse(sources.resolveStart(track("a")).seekable)
        kbps = null
        assertTrue(sources.resolveStart(track("a")).seekable)
    }

    @Test
    fun aSongAlreadyInTheCacheIsPlayedFromItNotStreamedAgain() = runBlocking<Unit> {
        val copy = cachedAlready("a")
        val source = sources.resolveStart(track("a"))
        assertEquals(SongSource.OnPhone(copy), source)
        assertTrue(source.seekable)
        assertEquals(emptyList(), fetched)
    }

    /** A copy kept at another quality is not "already have it at the quality wanted now": it is streamed and fetched afresh. */
    @Test
    fun aCopyAtAnotherQualityDoesNotCount() = runBlocking<Unit> {
        wifi = false
        cachedAlready("a", kbps = 320)
        assertIs<SongSource.Streamed>(sources.resolveStart(track("a")))
    }

    @Test
    fun whereThePlayerCannotFetchTheUrlTheSongIsFetchedIntoTheCacheFirst() = runBlocking<Unit> {
        playerCanFetch = false
        val source = sources.resolveStart(track("a"))
        assertEquals(SongSource.OnPhone(cache.file("srv:a", 192)), source)
        assertTrue(cache.has("srv:a", 192))
        assertEquals(listOf("srv:a"), fetched)
    }

    /** The one policy for both schemes: what decides is whether the player can fetch the URL, not which scheme it has. */
    @Test
    fun httpAndHttpsAreTreatedAlike() = runBlocking<Unit> {
        wifi = false
        api = FakeStreams(scheme = "http")
        assertEquals("http://server/stream?id=srv:a&kbps=192", (sources.resolveStart(track("a")) as SongSource.Streamed).url)
        api = FakeStreams(scheme = "https")
        assertEquals("https://server/stream?id=srv:b&kbps=192", (sources.resolveStart(track("b")) as SongSource.Streamed).url)
    }

    // ---- a song whose server is out ----

    @Test
    fun aSongWhoseServerIsOutPlaysFromAnyCopyOfItThePhoneHas() = runBlocking<Unit> {
        val copy = cachedAlready("a", kbps = 320)
        serverUsable = false
        assertEquals(SongSource.OnPhone(copy), sources.resolveStart(track("a")))
        assertEquals(emptyList(), fetched)
    }

    @Test
    fun withNoCopyItGetsAStandInThatDoesNotExistAndNothingIsFetchedOrStreamed() = runBlocking<Unit> {
        serverUsable = false
        val source = sources.resolveStart(track("a"))
        assertIs<SongSource.OnPhone>(source)
        assertEquals(cache.placeholder("srv:a"), source.file)
        assertFalse(source.file.exists())
        assertEquals(emptyList(), fetched)
    }

    @Test
    fun aServerThatWasRemovedFailsASongThatNeedsIt() = runBlocking<Unit> {
        api = null
        assertFailsWith<IOException> { sources.resolveStart(track("a")) }
    }

    @Test
    fun aServerThatWasRemovedStillPlaysADownloadedSong() = runBlocking<Unit> {
        api = null
        val download = File(root, "song.flac").apply { writeBytes(ByteArray(8)) }
        assertEquals(SongSource.OnPhone(download), sources.resolveStart(track("a", localFilePath = download.path)))
    }

    // ---- a whole queue ----

    private val queue get() = List(7) { track("t$it") }

    @Test
    fun onWifiEveryUncachedSongIsFetchedAheadAndNoneIsStreamed() = runBlocking<Unit> {
        val resolved = sources.resolveQueue(queue, current = 1)!!
        assertTrue(resolved.all { it is SongSource.OnPhone })
        assertEquals(7, fetched.size)
    }

    @Test
    fun offWifiOnlyThePlayingSongAndTheNextThreeAreFetchedAndTheRestStream() = runBlocking<Unit> {
        wifi = false
        val resolved = sources.resolveQueue(queue, current = 1)!!
        assertEquals(setOf("srv:t1", "srv:t2", "srv:t3", "srv:t4"), fetched.toSet())
        assertEquals(listOf(true, false, false, false, false, true, true), resolved.map { it is SongSource.Streamed })
    }

    @Test
    fun offWifiASongBeyondTheFetchedRangeThatIsCachedPlaysFromItsFile() = runBlocking<Unit> {
        wifi = false
        val copy = cachedAlready("t6")
        val resolved = sources.resolveQueue(queue, current = 0)!!
        assertEquals(SongSource.OnPhone(copy), resolved[6])
    }

    @Test
    fun offWifiWherePlayerCannotFetchTheUrlEverythingIsStillFetched() = runBlocking<Unit> {
        wifi = false
        playerCanFetch = false
        val resolved = sources.resolveQueue(queue, current = 0)!!
        assertTrue(resolved.all { it is SongSource.OnPhone })
        assertEquals(7, fetched.size)
    }

    @Test
    fun aQueueIsDecidedAgainstOneReadingOfTheQuality() = runBlocking<Unit> {
        sources.resolveQueue(queue, current = 0)
        assertEquals(1, kbpsAsked)
    }

    @Test
    fun aSupersededQueueResolvesToNothingAndFetchesNothing() = runBlocking<Unit> {
        assertNull(sources.resolveQueue(queue, current = 0) { false })
        assertEquals(emptyList(), fetched)
        assertNotNull(sources.resolveQueue(queue, current = 0) { true })
    }

    @Test
    fun aSongThatCannotBeFetchedFailsTheWholeQueue() = runBlocking<Unit> {
        api = object : SongStreams {
            override fun streamUrl(songId: String, maxBitRateKbps: Int?) = "https://server/$songId"
            override suspend fun streamToFile(songId: String, destination: File, maxBitRateKbps: Int?, lease: FetchGate.Lease?) {
                if (songId == "srv:t2") throw IOException("connection reset")
                destination.writeBytes(ByteArray(8))
            }
        }
        assertFailsWith<IOException> { sources.resolveQueue(queue, current = 0) }
        assertFalse(cache.has("srv:t2", 192), "a failed fetch leaves nothing in the cache")
    }

    @Test
    fun aSongThatCannotBeFetchedIsReportedByItselfAndTheOthersStillArrive() = runBlocking<Unit> {
        api = object : SongStreams {
            override fun streamUrl(songId: String, maxBitRateKbps: Int?) = "https://server/$songId"
            override suspend fun streamToFile(songId: String, destination: File, maxBitRateKbps: Int?, lease: FetchGate.Lease?) {
                if (songId == "srv:t2") throw IOException("connection reset")
                destination.writeBytes(ByteArray(8))
            }
        }
        val arrived = mutableListOf<Int>()
        val failed = mutableListOf<Int>()
        sources.resolveQueueEach(queue, current = 0, onFailed = { i, _ -> failed += i }) { i, _ -> arrived += i }
        assertEquals(listOf(queue.indexOfFirst { it.title == "t2" }), failed)
        assertEquals(queue.indices.filter { it !in failed }, arrived, "every other song was handed over, in order")
    }

    private fun withLowStart(waitMs: Long = 300) = TrackSources(
        cache = cache, apiFor = { api }, serverUsable = { serverUsable }, priorityOf = { null }, streamKbps = { kbps }, onWifi = { wifi },
        canStream = { playerCanFetch }, fileFirstWaitMs = 50, lowStartWaitMs = waitMs, lowStartKbps = 64,
    )

    @Test
    fun aStartWhoseFileIsSlowPlaysFromASmallCopyInsteadOfStreaming() = runBlocking<Unit> {
        api = FakeStreams(fetchTakesMsAt = mapOf(192 to 5_000L, 64 to 0L))
        val source = withLowStart().resolveStart(track("t1"))
        assertTrue(source is SongSource.OnPhone && source.lowQuality, "a file, not a stream: $source")
        assertTrue(source.seekable)
        assertEquals(64, (api as FakeStreams).fetchedAt.last(), "the small copy was the one that finished")
    }

    @Test
    fun aStartThatCannotGetEvenTheSmallCopyInTimeStillStreams() = runBlocking<Unit> {
        api = FakeStreams(fetchTakesMs = 5_000L)
        val source = withLowStart(waitMs = 80).resolveStart(track("t1"))
        assertTrue(source is SongSource.Streamed, "$source")
    }

    @Test
    fun aSongAlreadyAskedForAtOrBelowTheSmallBitrateGetsNoSmallCopy() = runBlocking<Unit> {
        api = FakeStreams(fetchTakesMs = 5_000L)
        kbps = 64
        val source = withLowStart().resolveStart(track("t1"))
        assertTrue(source is SongSource.Streamed, "nothing smaller to fall back to: $source")
    }

    @Test
    fun aCachedOrDownloadedSongNeverGetsASmallCopy() = runBlocking<Unit> {
        cachedAlready("t1")
        val source = withLowStart().resolveStart(track("t1"))
        assertTrue(source is SongSource.OnPhone && !source.lowQuality)
        assertEquals(emptyList(), fetched)
    }

    @Test
    fun theRealCopyCanBeFetchedAfterwardsForTheNextPlay() = runBlocking<Unit> {
        val s = withLowStart()
        s.fetchFullQuality(track("t1"))
        assertTrue(cache.has("srv:t1", 192), "the full-quality file is in the cache")
    }

    private fun oldOpusCopy(id: String): File = cachedAlready(id).apply { writeBytes("OggS-old".toByteArray()) }

    private fun until(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 2_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(condition())
    }

    @Test
    fun theStartingSongKeepsItsOpusCopyThisTimeAndGetsTheMp3Next() = runBlocking {
        val old = oldOpusCopy("a")
        val first = assertIs<SongSource.OnPhone>(sources.resolveStart(track("a")))
        assertEquals(old, first.file)
        until { File("${old.path}.new").exists() }
        assertEquals("OggS-old", old.readText(), "the file being played is left alone")

        sources.resolveStart(track("a"))
        assertEquals(8, old.readBytes().size)
        assertTrue(old.readBytes().all { it == 0.toByte() })
        assertEquals(listOf("srv:a"), fetched)
    }

    @Test
    fun aQueuedSongsOpusCopyIsReplacedBeforeItsTurn() = runBlocking {
        val old = oldOpusCopy("b")
        cachedAlready("a")
        sources.resolveQueue(listOf(track("a"), track("b")), current = 0)
        assertTrue(old.readBytes().all { it == 0.toByte() })
        assertFalse(File("${old.path}.new").exists())
    }

    @Test
    fun aFailedRefetchKeepsTheOpusCopy() = runBlocking {
        val old = oldOpusCopy("b")
        api = object : SongStreams {
            override fun streamUrl(songId: String, maxBitRateKbps: Int?) = "https://server/$songId"
            override suspend fun streamToFile(songId: String, destination: File, maxBitRateKbps: Int?, lease: FetchGate.Lease?) = throw IOException("offline")
        }
        val source = assertNotNull(sources.resolveQueue(listOf(track("b")), current = 5)).single()
        assertEquals(old, assertIs<SongSource.OnPhone>(source).file)
        assertEquals("OggS-old", old.readText())
    }

    @Test
    fun anOpusDownloadIsReplacedToo() = runBlocking {
        val download = File(root, "song.mp3").apply { writeBytes("OggS-old".toByteArray()) }
        cachedAlready("a")
        sources.resolveQueue(listOf(track("a"), track("b", download.path)), current = 0)
        assertTrue(download.readBytes().all { it == 0.toByte() })
    }
}
