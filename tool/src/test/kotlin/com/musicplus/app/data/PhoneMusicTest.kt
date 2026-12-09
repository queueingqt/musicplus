package com.musicplus.app.data

import com.musicplus.app.data.PhoneMusic.Existing
import com.musicplus.app.data.PhoneMusic.Found
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneMusicTest {
    private fun tags(
        title: String? = "Song", artist: String? = "Artist", album: String? = "Album", albumArtist: String? = null,
        track: Int? = 1, sec: Int = 100, art: Boolean = false,
    ) = FileTags(title, artist, albumArtist, album, track, sec, 1999, "Rock", art)

    private fun found(id: String, tags: FileTags?, path: String = "/f/$id.mp3") = Found("phone:$id", path, tags)

    private val empty = Existing(emptyList(), emptyList(), emptyList(), emptyList())

    /** What the database holds after [plan] was applied to [before]. */
    private fun applied(before: Existing, plan: PhoneMusic.Plan) = Existing(
        before.tracks.filter { it.id !in plan.removedTrackIds } + plan.tracks,
        before.albums.filter { it.id !in plan.removedAlbumIds && plan.albums.none { n -> n.id == it.id } } + plan.albums,
        before.artists.filter { it.id !in plan.removedArtistIds && plan.artists.none { n -> n.id == it.id } } + plan.artists,
        before.downloads.filter { it.songId !in plan.removedDownloadIds && plan.downloads.none { n -> n.songId == it.songId } } + plan.downloads,
    )

    @Test
    fun newFilesBecomeSongsAlbumsArtistsAndCompleteDownloads() {
        val plan = PhoneMusic.plan(empty, listOf(found("a", tags(title = "One", track = 1, sec = 100)), found("b", tags(title = "Two", track = 2, sec = 50))), 5L)
        assertEquals(listOf("One", "Two"), plan.tracks.map { it.title })
        assertEquals(1, plan.albums.size)
        assertEquals(2, plan.albums.single().songCount)
        assertEquals(150, plan.albums.single().durationSec)
        assertEquals(1, plan.artists.size)
        assertEquals(1, plan.artists.single().albumCount)
        assertTrue(plan.downloads.all { it.status == DownloadStatus.COMPLETE && it.localFilePath != null })
        assertTrue(plan.tracks.all { ServerScope.isPhone(it.id) } && plan.albums.all { ServerScope.isPhone(it.id) } && plan.artists.all { ServerScope.isPhone(it.id) })
    }

    @Test
    fun aFileWithNoTagsStillGetsATitleFromItsNameAndUnknownArtistAndAlbum() {
        val plan = PhoneMusic.plan(empty, listOf(found("a", tags(title = null, artist = null, album = null), path = "/f/My Tune.flac")), 0L)
        val song = plan.tracks.single()
        assertEquals("My Tune", song.title)
        assertEquals(PhoneMusic.UNKNOWN_ARTIST, song.artistName)
        assertEquals(PhoneMusic.UNKNOWN_ALBUM, song.albumName)
        assertEquals("flac", song.suffix)
    }

    @Test
    fun aCompilationIsOneAlbumUnderItsAlbumArtistWhileSongsKeepTheirOwnArtists() {
        val plan = PhoneMusic.plan(
            empty,
            listOf(
                found("a", tags(artist = "X", albumArtist = "Various", album = "Hits")),
                found("b", tags(artist = "Y", albumArtist = "Various", album = "Hits")),
            ),
            0L,
        )
        assertEquals(1, plan.albums.size)
        assertEquals("Various", plan.albums.single().artistName)
        assertEquals(listOf("X", "Y"), plan.tracks.map { it.artistName })
        assertEquals(setOf("X", "Y", "Various"), plan.artists.map { it.name }.toSet())
    }

    @Test
    fun theSameAlbumNameByTwoArtistsIsTwoAlbums() {
        val plan = PhoneMusic.plan(empty, listOf(found("a", tags(artist = "X", album = "Greatest")), found("b", tags(artist = "Y", album = "Greatest"))), 0L)
        assertEquals(2, plan.albums.size)
    }

    @Test
    fun anEmbeddedPictureBecomesTheCoverArtOfTheSongAndItsAlbum() {
        val plan = PhoneMusic.plan(empty, listOf(found("a", tags(art = false)), found("b", tags(art = true))), 0L)
        assertNull(plan.tracks.first().coverArtId)
        assertEquals("phone:b", plan.tracks.last().coverArtId)
        assertEquals("phone:b", plan.albums.single().coverArtId)
    }

    @Test
    fun aScanThatFindsNothingNewChangesNothing() {
        val first = PhoneMusic.plan(empty, listOf(found("a", tags()), found("b", tags(album = "Other"))), 1L)
        val db = applied(empty, first)
        val again = PhoneMusic.plan(db, listOf(found("a", null), found("b", null)), 2L)
        assertTrue(again.isEmpty, "known files are not opened and nothing is rewritten")
    }

    @Test
    fun aNewFileJoinsAnExistingAlbumAndKeepsWhatWasThereAndItsFavorite() {
        val db0 = applied(empty, PhoneMusic.plan(empty, listOf(found("a", tags(track = 1))), 1L))
        val starred = db0.copy(tracks = db0.tracks.map { it.copy(starred = true) }, albums = db0.albums.map { it.copy(starred = true) })
        val plan = PhoneMusic.plan(starred, listOf(found("a", null), found("b", tags(title = "Two", track = 2))), 2L)
        assertEquals(listOf("Two"), plan.tracks.map { it.title })
        val album = plan.albums.single()
        assertEquals(2, album.songCount)
        assertTrue(album.starred, "the album's favorite survives a rescan")
        assertTrue(plan.removedTrackIds.isEmpty())
    }

    @Test
    fun aFileThatWentTakesItsSongDownloadAndEmptyAlbumAndArtistWithIt() {
        val db = applied(empty, PhoneMusic.plan(empty, listOf(found("a", tags()), found("b", tags(artist = "Other", album = "Elsewhere"))), 1L))
        val plan = PhoneMusic.plan(db, listOf(found("a", null)), 2L)
        assertEquals(listOf("phone:b"), plan.removedTrackIds)
        assertEquals(listOf("phone:b"), plan.removedDownloadIds)
        assertEquals(1, plan.removedAlbumIds.size)
        assertEquals(1, plan.removedArtistIds.size)
    }

    @Test
    fun anEmptyFolderRemovesEverything() {
        val db = applied(empty, PhoneMusic.plan(empty, listOf(found("a", tags())), 1L))
        val plan = PhoneMusic.plan(db, emptyList(), 2L)
        assertEquals(1, plan.removedTrackIds.size)
        assertEquals(1, plan.removedAlbumIds.size)
        assertEquals(1, plan.removedArtistIds.size)
    }

    @Test
    fun anUnreadableNewFileIsLeftOut() {
        val plan = PhoneMusic.plan(empty, listOf(Found("phone:x", "/f/x.mp3", null)), 0L)
        assertTrue(plan.isEmpty)
    }

    @Test
    fun aMissingDownloadRowIsMendedForAKnownSong() {
        val db = applied(empty, PhoneMusic.plan(empty, listOf(found("a", tags())), 1L))
        val broken = db.copy(downloads = emptyList())
        val plan = PhoneMusic.plan(broken, listOf(found("a", null)), 2L)
        assertEquals(1, plan.downloads.size)
        assertTrue(plan.tracks.isEmpty())
    }

    // ---- ids and which files count ----

    @Test
    fun anIdFollowsTheFileButNotAnotherUnderTheSameName() {
        val root = createTempDirectory().toFile()
        val file = File(root, "a/one.mp3").also { it.parentFile!!.mkdirs(); it.writeBytes(ByteArray(10)); it.setLastModified(1_000_000) }
        val id = PhoneMusic.idOf(root, file)
        assertEquals(id, PhoneMusic.idOf(root, file))
        assertTrue(ServerScope.isPhone(id))
        file.writeBytes(ByteArray(20))
        assertNotEquals(id, PhoneMusic.idOf(root, file), "a replaced file is a new song")
    }

    @Test
    fun onlyAudioFilesCountAndHiddenOnesDont() {
        val root = createTempDirectory().toFile()
        fun f(name: String) = File(root, name).also { it.writeBytes(byteArrayOf(1)) }
        assertTrue(PhoneMusic.isAudio(f("a.MP3")) && PhoneMusic.isAudio(f("b.flac")) && PhoneMusic.isAudio(f("c.opus")) && PhoneMusic.isAudio(f("d.m4a")))
        assertTrue(!PhoneMusic.isAudio(f("notes.txt")) && !PhoneMusic.isAudio(f("cover.jpg")) && !PhoneMusic.isAudio(f(".hidden.mp3")) && !PhoneMusic.isAudio(f("x.mp3.part")))
    }

    @Test
    fun summaryCountsAudioAndDeleteFilesEmptiesTheFolderButKeepsIt() = kotlinx.coroutines.runBlocking {
        val root = createTempDirectory().toFile()
        File(root, "a/one.mp3").also { it.parentFile!!.mkdirs(); it.writeBytes(ByteArray(10)) }
        File(root, "two.flac").writeBytes(ByteArray(30))
        File(root, "notes.txt").writeBytes(ByteArray(5))
        // Neither call touches the database, so a dao that refuses every call proves it.
        val dao = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PhoneLibraryDao::class.java)) { _, _, _ -> error("dao used") } as PhoneLibraryDao
        val music = PhoneMusic(root, dao, PhoneMusic.TagReader { null })
        assertEquals(PhoneMusic.Summary(2, 40L), music.summary())
        music.deleteFiles()
        assertTrue(root.isDirectory && root.listFiles()!!.isEmpty())
        assertEquals(PhoneMusic.Summary(0, 0L), music.summary())
    }
}
