package com.musicplus.app.data

import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Plex backend against a Plex of our own (see [FakePlexServer]): what goes on the wire, and what the app is handed back. */
class PlexTest {
    private val plex = FakePlexServer()
    private val closeables = mutableListOf<AutoCloseable>().apply { add(plex) }
    private val reachability = mutableListOf<Boolean>()

    @AfterTest
    fun cleanUp() = closeables.forEach { it.close() }

    private fun config(token: String = plex.token, addresses: List<String> = emptyList(), base: String = plex.base) =
        PlexConfig(base, token, "client-1", plex.machineId, addresses)

    private fun api(config: PlexConfig = config()) =
        PlexApi("srv", PlexClient(config, onReachable = { reachability += it }).also { closeables += it })

    // --- Signing in ---

    @Test
    fun aTokenTheServerKnowsIsAcceptedAndOneItDoesNotIsRefusedWith401() = runBlocking<Unit> {
        assertTrue(api().checkLogin().isSuccess)
        val refused = api(config(token = "wrong")).checkLogin().exceptionOrNull()
        assertIs<PlexApiException>(refused)
        assertEquals(401, refused.code)
    }

    @Test
    fun identityAloneDoesNotProveTheTokenSoLoginIsAskedOfTheLibrary() = runBlocking<Unit> {
        api(config(token = "wrong")).checkLogin()
        assertTrue(plex.requested("/library/sections").isNotEmpty())
    }

    @Test
    fun everyRequestSaysWhoIsAskingAndCarriesTheToken() = runBlocking<Unit> {
        api().getArtists()
        val first = plex.requests.first { it.path == "/library/sections" }
        assertEquals("client-1", first.headers["x-plex-client-identifier"])
        assertEquals("Music+", first.headers["x-plex-product"])
        assertEquals("good-token", first.headers["x-plex-token"])
        assertEquals("application/json", first.headers["accept"])
    }

    @Test
    fun theLinkCodeIsAskedForUnderTheClientIdAndShownAsTheShortCode() = runBlocking<Unit> {
        val account = PlexAccount("client-1", plex.base).also { closeables += it }
        val pin = account.requestPin().getOrThrow()
        assertEquals("AB12", pin.code)
        assertEquals("client-1", plex.requested("/api/v2/pins").single().headers["x-plex-client-identifier"])
        assertTrue(plex.requested("/api/v2/pins").single().query.keys.none { it == "strong" }, "the strong code cannot be typed at plex.tv/link")
    }

    @Test
    fun theLinkWaitsUntilTheCodeIsClaimedAndThenHasTheToken() = runBlocking<Unit> {
        val account = PlexAccount("client-1", plex.base).also { closeables += it }
        val pin = account.requestPin().getOrThrow()
        assertNull(account.claimedToken(pin).getOrThrow())
        plex.claimedToken = "account-token"
        assertEquals("account-token", account.awaitToken(pin, intervalMs = 10, timeoutMs = 1_000))
    }

    @Test
    fun aCodeNobodyClaimsGivesUpInsteadOfWaitingForever() = runBlocking<Unit> {
        val account = PlexAccount("client-1", plex.base).also { closeables += it }
        assertNull(account.awaitToken(account.requestPin().getOrThrow(), intervalMs = 10, timeoutMs = 50))
    }

    @Test
    fun theAccountsServersAreListedWithLocalAddressesFirstAndTheRelayLastAndPlayersLeftOut() = runBlocking<Unit> {
        val account = PlexAccount("client-1", plex.base).also { closeables += it }
        val servers = account.servers("account-token").getOrThrow()
        val nas = servers.single()
        assertEquals("Home NAS", nas.name)
        assertEquals(plex.machineId, nas.machineId)
        assertEquals(listOf(plex.base, "https://203-0-113-5.abc.plex.direct:32400", "https://relay.example:443"), nas.addresses)
        assertEquals("good-token", nas.token, "the server's own token, which is what a shared server needs")
    }

    @Test
    fun anAccountTokenPlexDoesNotKnowIsRefusedWith401() = runBlocking<Unit> {
        val account = PlexAccount("client-1", plex.base).also { closeables += it }
        val error = account.servers("nope").exceptionOrNull()
        assertIs<PlexApiException>(error)
        assertEquals(401, error.code)
    }

    @Test
    fun theFirstAddressThatAnswersAsThisServerIsChosen() = runBlocking<Unit> {
        val account = PlexAccount("client-1", plex.base).also { closeables += it }
        val dead = "http://127.0.0.1:${ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }}"
        val choice = PlexServerChoice("Home", plex.machineId, plex.token, true, listOf(dead, plex.base))
        assertEquals(plex.base, account.firstReachable(choice))
        val other = PlexServerChoice("Home", "some-other-machine", plex.token, true, listOf(plex.base))
        assertNull(account.firstReachable(other.copy()), "an address that answers as a different server is not this one")
    }

    // --- ServerLogin ---

    @Test
    fun savingAPlexServerSignsInAndLearnsItsMachineIdAndMakesItsOwnClientId() = runBlocking<Unit> {
        val login = ServerLogin({ "device" }, "1")
        val result = login.forSaving(ServerDraft(ServerKind.PLEX, "NAS", plex.base, "", "", plexToken = plex.token))
        val accepted = assertIs<LoginResult.Accepted>(result)
        assertEquals(plex.machineId, accepted.plex?.machineId)
        assertTrue(accepted.plex!!.clientId.startsWith("musicplus-"))
    }

    @Test
    fun aWrongPlexTokenIsRejectedAndAnAddressThatIsNotPlexFails() = runBlocking<Unit> {
        val login = ServerLogin({ "device" }, "1")
        assertIs<LoginResult.Rejected>(login.test(ServerDraft(ServerKind.PLEX, "NAS", plex.base, "", "", plexToken = "wrong")))
        val dead = "http://127.0.0.1:${ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }}"
        assertIs<LoginResult.Failed>(login.test(ServerDraft(ServerKind.PLEX, "NAS", dead, "", "", plexToken = plex.token)))
    }

    @Test
    fun aPlexProfileKeepsItsTokenAndIdentityAndNothingElseDoes() {
        val draft = ServerDraft(ServerKind.PLEX, "NAS", "http://h:32400/", "", "", plexToken = "t", plexAddresses = listOf("https://x"))
        val profile = draft.toProfile("id1", plex = PlexLink("c", "m", listOf("https://x")))
        assertEquals("t", profile.plexToken)
        assertEquals("c", profile.plexClientId)
        assertEquals("m", profile.plexMachineId)
        assertEquals("http://h:32400", profile.baseUrl)
        assertNull(ServerDraft(ServerKind.SUBSONIC, "S", "http://h", "u", "p", plexToken = "stray").toProfile("id2").plexToken)
    }

    @Test
    fun aTypedAddressGetsASchemeAndPlexsPort() {
        assertEquals("http://192.168.1.10:32400", normalizePlexAddress("192.168.1.10"))
        assertEquals("http://nas.local:8000", normalizePlexAddress(" nas.local:8000/ "))
        assertEquals("https://plex.example.com", normalizePlexAddress("https://plex.example.com/").replace(":32400", ""))
        assertEquals("", normalizePlexAddress("  "))
    }

    // --- Browsing ---

    @Test
    fun artistsAlbumsAndSongsComeBackScopedAndInTheAppsUnits() = runBlocking<Unit> {
        val api = api()
        val artist = api.getArtists().single()
        assertEquals("srv:10", artist.id)
        assertEquals(1, artist.albumCount)

        val detail = assertNotNull(api.getArtist("srv:10"))
        assertEquals(listOf("srv:2001"), detail.albums.map { it.id })

        val album = assertNotNull(api.getAlbum("srv:2001"))
        assertEquals(3, album.songCount)
        assertEquals(90, album.durationSec)
        assertEquals("Rock", album.genre)
        val song = album.songs.first()
        assertEquals("srv:1001", song.id)
        assertEquals("srv:2001", song.albumId)
        assertEquals("srv:10", song.artistId)
        assertEquals("The Amplifiers", song.artist)
        assertEquals(30, song.durationSec)
        assertEquals("mp3", song.suffix)
        assertEquals(240678L, song.sizeBytes)
        assertEquals("srv:/library/metadata/2001/thumb/1700", song.coverArtId, "the album's picture, so it is fetched once, not per song")
    }

    @Test
    fun pagesAreCutAtTheOffsetAndOnlyMusicSectionsAreAsked() = runBlocking<Unit> {
        val api = api()
        assertEquals(listOf("srv:1002", "srv:1003"), api.getSongsPage(2, 1).map { it.id })
        assertEquals(emptyList(), api.getSongsPage(5, 3))
        assertTrue(plex.requests.none { it.path == "/library/sections/2/all" }, "the films section is not music")
    }

    @Test
    fun searchSplitsTheHubsByTypeAndIgnoresWhatIsNotMusic() = runBlocking<Unit> {
        val result = api().search("amp")
        assertEquals(listOf("srv:10"), result.artists.map { it.id })
        assertEquals(listOf("srv:2001"), result.albums.map { it.id })
        assertEquals(listOf("srv:1001"), result.songs.map { it.id })
        assertEquals("amp", plex.requested("/hubs/search").single().query["query"])
        assertEquals(ApiSearchResult(), api().search("  "))
    }

    @Test
    fun anIdFromAnotherServerIsNeverSentToThisOne() = runBlocking<Unit> {
        assertFailsWith<IllegalArgumentException> { api().getAlbum("other:2001") }
    }

    // --- Favourites ---

    @Test
    fun aHeartIsAFiveStarRatingAndFourStarsAndUpCountsAsStarred() = runBlocking<Unit> {
        val api = api()
        api.star("srv:1002")
        val rate = plex.requested("/:/rate").single()
        assertEquals("PUT", rate.method)
        assertEquals("1002", rate.query["key"])
        assertEquals("com.plexapp.plugins.library", rate.query["identifier"])
        assertEquals("10", rate.query["rating"])
        assertEquals(listOf(true), api.getAlbum("srv:2001")!!.songs.filter { it.id == "srv:1002" }.map { it.starred })
        assertEquals(listOf(false), api.getAlbum("srv:2001")!!.songs.filter { it.id == "srv:1001" }.map { it.starred })
        api.unstar("srv:1002")
        assertEquals("0", plex.requested("/:/rate").last().query["rating"])
    }

    // --- Playlists ---

    @Test
    fun aPlaylistIsReadWithItsEntriesInOrder() = runBlocking<Unit> {
        val api = api()
        assertEquals(listOf("srv:900"), api.getPlaylists().map { it.id })
        val playlist = assertNotNull(api.getPlaylist("srv:900"))
        assertEquals(listOf("srv:1001", "srv:1002", "srv:1003"), playlist.entries.map { it.id })
    }

    @Test
    fun aPlaylistIsMadeByNamingItsSongsToPlexByUri() = runBlocking<Unit> {
        val created = assertNotNull(api().createPlaylist("Trip", listOf("srv:1003", "srv:1001")))
        val post = plex.requests.last { it.path == "/playlists" && it.method == "POST" }
        assertEquals("audio", post.query["type"])
        assertEquals("Trip", post.query["title"])
        assertEquals("server://machine-1/com.plexapp.plugins.library/library/metadata/1003,1001", post.query["uri"])
        assertEquals("srv:900", created.id)
    }

    @Test
    fun aSongIsRemovedByItsEntryIdNotItsSongId() = runBlocking<Unit> {
        api().removeSongFromPlaylist("srv:900", 1)
        assertEquals(listOf("1001", "1003"), plex.playlist.map { it.second })
        assertEquals("DELETE", plex.requested("/playlists/900/items/502").single().method)
    }

    @Test
    fun aPlaylistIsReorderedByMovesAndAnAlreadyPlacedEntryIsNotTouched() = runBlocking<Unit> {
        api().reorderPlaylist("srv:900", "Road", listOf("srv:1003", "srv:1001", "srv:1002"))
        assertEquals(listOf("1003", "1001", "1002"), plex.playlist.map { it.second })
        val moves = plex.requests.filter { it.path.endsWith("/move") }
        assertEquals(1, moves.size, "one move puts the last first and the rest follow")
        assertNull(moves.single().query["after"], "the first place is asked for with no 'after'")
    }

    @Test
    fun aReorderThatDoesNotAddUpIsRefusedBeforeAnythingIsMoved() = runBlocking<Unit> {
        assertFailsWith<IllegalArgumentException> { api().reorderPlaylist("srv:900", "Road", listOf("srv:1001")) }
        assertTrue(plex.requests.none { it.path.endsWith("/move") })
    }

    // --- Audio ---

    @Test
    fun aSongSeenInAListingStreamsTheOriginalFileFromItsPart() = runBlocking<Unit> {
        val api = api()
        api.getAlbum("srv:2001")
        val url = api.streamUrl("srv:1001", null)
        assertTrue(url.startsWith("${plex.base}/library/parts/1001/1700/file.mp3?"), url)
        assertTrue("X-Plex-Token=good-token" in url && "X-Plex-Client-Identifier=client-1" in url, "the player cannot send headers, so the URL carries them")
    }

    @Test
    fun aSongSeenOnlyByIdAndACappedBitrateGoThroughTheTranscoder() = runBlocking<Unit> {
        val api = api()
        val direct = api.streamUrl("srv:1001", null)
        assertTrue("/music/:/transcode/universal/start.mp3" in direct && "directPlay=1" in direct && "path=%2Flibrary%2Fmetadata%2F1001" in direct, direct)
        api.getAlbum("srv:2001")
        val capped = api.streamUrl("srv:1001", 128)
        assertTrue("start.mp3" in capped && "directPlay=0" in capped && "musicBitrate=128" in capped, capped)
    }

    @Test
    fun aDownloadIsTheOriginalFileEvenForASongThatWasNeverListed() = runBlocking<Unit> {
        val file = File.createTempFile("plex", ".mp3").also { closeables += AutoCloseable { it.delete() } }
        api().downloadToFile("srv:1002", file)
        assertContentEquals("AUDIO-BYTES".toByteArray(), file.readBytes())
        val part = plex.requested("/library/parts/1002/1700/file.mp3").single()
        assertEquals("1", part.query["download"])
    }

    @Test
    fun aCappedDownloadIsAskedOfTheTranscoderAsAWholeFile() = runBlocking<Unit> {
        val file = File.createTempFile("plex", ".mp3").also { closeables += AutoCloseable { it.delete() } }
        api().streamToFile("srv:1001", file, maxBitRateKbps = 96)
        assertContentEquals("TRANSCODED-BYTES".toByteArray(), file.readBytes())
        assertEquals("1", plex.requested("/music/:/transcode/universal/start.mp3").single().query["download"])
    }

    @Test
    fun coverArtGoesThroughPlexsOwnResizerAtTheSizeAsked() = runBlocking<Unit> {
        val bytes = api().coverArtBytes("srv:/library/metadata/2001/thumb/1700", 300)
        assertContentEquals("PICTURE".toByteArray(), bytes)
        val request = plex.requested("/photo/:/transcode").single()
        assertEquals("/library/metadata/2001/thumb/1700", request.query["url"])
        assertEquals("300", request.query["width"])
        assertEquals("0", request.query["upscale"])
    }

    @Test
    fun lyricsComeFromTheSongsLyricStreamAndKeepTheirTimes() = runBlocking<Unit> {
        val entry = api().getLyrics("srv:1001").single()
        assertTrue(entry.synced)
        assertEquals(listOf(1500L, 3000L), entry.lines.map { it.startMs })
        assertEquals(listOf("First line", "Second line"), entry.lines.map { it.text })
    }

    @Test
    fun aPlainLyricSheetHasNoTimesAndAnEmptyOneHasNoLyrics() {
        val plain = parseLyrics("one\n\ntwo\n[ar:Someone]")!!
        assertEquals(false, plain.synced)
        assertEquals(listOf("one", "two"), plain.lines.map { it.text })
        assertNull(parseLyrics("  \n"))
    }

    // --- Popular, similar, reporting ---

    @Test
    fun similarSongsAreTheServersNearestAndTopSongsComeFromTheArtistsLeaves() = runBlocking<Unit> {
        val api = api()
        assertEquals(listOf("srv:1002", "srv:1003"), api.getSimilarSongs("srv:1001", 5).map { it.id })
        assertEquals(2, api.getTopSongs("srv:10", "The Amplifiers", 2).size)
    }

    @Test
    fun theTimelineSaysWhatIsPlayingAndWhereUnderTheListeningSession() = runBlocking<Unit> {
        val api = api()
        api.reportPlaybackStart("srv:1001", 0, "session-9")
        api.reportPlaybackProgress("srv:1001", 12_000, true, "session-9")
        api.reportPlaybackStopped("srv:1001", 20_000, "session-9")
        val sent = plex.requested("/:/timeline")
        assertEquals(listOf("playing", "paused", "stopped"), sent.map { it.query["state"] })
        assertEquals(listOf("0", "12000", "20000"), sent.map { it.query["time"] })
        assertTrue(sent.all { it.query["ratingKey"] == "1001" && it.query["X-Plex-Session-Identifier"] == "session-9" })
    }

    @Test
    fun plexOffersTimelineReportingAndNoScrobbleRelay() = runBlocking<Unit> {
        val api = api()
        assertNotNull(api.playReporter)
        assertNull(api.scrobbler)
        assertEquals(Support.NO, api.probeCapabilities()[Capability.SCROBBLE])
    }

    // --- Reaching it ---

    @Test
    fun whenTheAddressStopsAnsweringTheNextOneThatIsThisServerIsUsedFromThenOn() = runBlocking<Unit> {
        val dead = "http://127.0.0.1:${ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }}"
        val api = api(config(base = dead, addresses = listOf(dead, plex.base)))
        assertEquals("srv:10", api.getArtists().single().id)
        assertTrue(api.streamUrl("srv:1001", null).startsWith(plex.base), "later requests, and the player's URL, use the address that answered")
    }

    @Test
    fun anAddressThatAnswersAsAnotherServerIsNotFailedOverTo() = runBlocking<Unit> {
        val dead = "http://127.0.0.1:${ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }}"
        val impostor = PlexClient(PlexConfig(dead, "good-token", "client-1", "some-other-machine", listOf(plex.base))).also { closeables += it }
        assertTrue(impostor.checkLogin().isFailure)
    }

    @Test
    fun aServerThatAnswersIsMarkedReachable() = runBlocking<Unit> {
        api().checkLogin()
        assertEquals(listOf(true), reachability.toList())
    }
}
