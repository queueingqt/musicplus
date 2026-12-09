package com.musicplus.app.data

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A Plex Media Server and a plex.tv in one: answers the calls [PlexClient], [PlexApi] and [PlexAccount] make, in the shapes the real
 * ones use (a `MediaContainer` envelope, string rating keys, durations in milliseconds, ratings 0-10, 401 for a token it does not know).
 * Every request is kept in [requests] for a test to look at.
 */
class FakePlexServer(val token: String = "good-token", val machineId: String = "machine-1") : AutoCloseable {
    class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>)

    val requests = CopyOnWriteArrayList<Request>()

    /** What the next link-code poll answers: null while the code is unclaimed. */
    @Volatile var claimedToken: String? = null

    /** Playlist 900's entries, as (entry id, track rating key), in order. */
    val playlist = CopyOnWriteArrayList(listOf(501L to "1001", 502L to "1002", 503L to "1003"))

    /** Ratings set through `/:/rate`, by rating key. */
    val ratings = HashMap<String, String>()

    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val acceptor = thread(isDaemon = true) {
        while (!listener.isClosed) {
            val socket = try { listener.accept() } catch (e: IOException) { return@thread }
            thread(isDaemon = true) { socket.use { serve(it) } }
        }
    }
    val base get() = "http://127.0.0.1:${listener.localPort}"

    override fun close() = listener.close()

    fun requested(path: String) = requests.filter { it.path == path }

    private fun track(key: String, title: String, index: Int, album: String = "2001") =
        """{"ratingKey":"$key","type":"track","title":"$title","parentTitle":"Vol. 1","grandparentTitle":"The Amplifiers","parentRatingKey":"$album","grandparentRatingKey":"10",""" +
            """"parentThumb":"/library/metadata/$album/thumb/1700","thumb":"/library/metadata/$key/thumb/1","index":$index,"duration":30000,"userRating":${ratings[key] ?: "null"},""" +
            """"Media":[{"audioCodec":"mp3","container":"mp3","Part":[{"key":"/library/parts/$key/1700/file.mp3","size":240678,"container":"mp3","Stream":[{"streamType":2},{"streamType":4,"key":"/library/streams/$key"}]}]}]}"""

    /** Rebuilt on every use, so a rating set through `/:/rate` shows in the next listing. */
    private val tracks get() = listOf(track("1001", "First", 1), track("1002", "Second", 2), track("1003", "Third", 3))
    private val album = """{"ratingKey":"2001","type":"album","title":"Vol. 1","parentTitle":"The Amplifiers","parentRatingKey":"10","thumb":"/library/metadata/2001/thumb/1700","year":2001,"leafCount":3,"Genre":[{"tag":"Rock"}]}"""
    private val artist = """{"ratingKey":"10","type":"artist","title":"The Amplifiers","thumb":"/library/metadata/10/thumb/1","childCount":1}"""

    private fun container(body: String, size: Int, total: Int? = null) =
        """{"MediaContainer":{"size":$size,${total?.let { "\"totalSize\":$it," } ?: ""}$body}}"""

    private fun items(list: List<String>, query: Map<String, String>): String {
        val start = query["X-Plex-Container-Start"]?.toInt() ?: 0
        val size = query["X-Plex-Container-Size"]?.toInt() ?: list.size
        val page = list.drop(start).take(size)
        return container("\"Metadata\":[${page.joinToString(",")}]", page.size, list.size)
    }

    private fun serve(socket: Socket) {
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val (method, target) = (input.readLine() ?: return).split(" ").let { it[0] to it[1] }
        val headers = HashMap<String, String>()
        while (true) {
            val line = input.readLine() ?: return
            if (line.isEmpty()) break
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
        }
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        requests += Request(method, path, query, headers)
        val given = headers["x-plex-token"] ?: query["X-Plex-Token"]
        val open = path == "/identity" || path.startsWith("/api/v2/")
        val (status, body) = if (!open && given != token) 401 to "" else route(method, path, query)
        reply(socket, status, body)
    }

    private fun route(method: String, path: String, query: Map<String, String>): Pair<Int, String> = when {
        path == "/identity" -> 200 to container("\"machineIdentifier\":\"$machineId\",\"version\":\"1.40.0\"", 0)
        path == "/library/sections" -> 200 to container(
            "\"Directory\":[{\"key\":\"1\",\"type\":\"artist\",\"title\":\"Music\"},{\"key\":\"2\",\"type\":\"movie\",\"title\":\"Films\"}]", 2,
        )
        path == "/library/sections/1/all" -> 200 to items(
            when (query["type"]) { "8" -> listOf(artist); "9" -> listOf(album); else -> tracks }, query,
        )
        path == "/library/metadata/10" -> 200 to container("\"Metadata\":[$artist]", 1)
        path == "/library/metadata/10/children" -> 200 to items(listOf(album), query)
        path == "/library/metadata/10/allLeaves" -> 200 to items(tracks, query)
        path == "/library/metadata/2001" -> 200 to container("\"Metadata\":[$album]", 1)
        path == "/library/metadata/2001/children" -> 200 to items(tracks, query)
        path.startsWith("/library/metadata/") && path.endsWith("/nearest") -> 200 to container("\"Metadata\":[${tracks[1]},${tracks[2]}]", 2)
        path.matches(Regex("/library/metadata/\\d{4}")) -> 200 to container("\"Metadata\":[${tracks.first { it.contains("\"ratingKey\":\"${path.substringAfterLast('/')}\"") }}]", 1)
        path == "/hubs/search" -> 200 to container(
            "\"Hub\":[{\"type\":\"artist\",\"Metadata\":[$artist]},{\"type\":\"album\",\"Metadata\":[$album]},{\"type\":\"track\",\"Metadata\":[${tracks[0]}]},{\"type\":\"movie\",\"Metadata\":[{\"ratingKey\":\"7\",\"type\":\"movie\",\"title\":\"A film\"}]}]", 4,
        )
        path == "/:/rate" -> { ratings[query["key"]!!] = query["rating"]!!; 200 to "" }
        path == "/:/timeline" -> 200 to ""
        path == "/library/streams/1001" -> 200 to "[00:01.50]First line\n[00:03.00]Second line\n"
        path.startsWith("/library/parts/") -> 200 to "AUDIO-BYTES"
        path == "/music/:/transcode/universal/start.mp3" -> 200 to "TRANSCODED-BYTES"
        path == "/photo/:/transcode" -> 200 to "PICTURE"
        path == "/playlists" && method == "GET" -> 200 to container(
            "\"Metadata\":[{\"ratingKey\":\"900\",\"type\":\"playlist\",\"title\":\"Road\",\"leafCount\":${playlist.size},\"duration\":90000,\"composite\":\"/playlists/900/composite/1\"}]", 1,
        )
        path == "/playlists" && method == "POST" -> {
            playlist.clear()
            playlist += query["uri"]!!.substringAfter("/library/metadata/", "").split(',').filter { it.isNotEmpty() }.mapIndexed { i, id -> (600L + i) to id }
            200 to container("\"Metadata\":[{\"ratingKey\":\"900\",\"type\":\"playlist\",\"title\":\"${query["title"]}\",\"leafCount\":${playlist.size}}]", 1)
        }
        path == "/playlists/900" && method == "GET" -> 200 to container("\"Metadata\":[{\"ratingKey\":\"900\",\"type\":\"playlist\",\"title\":\"Road\",\"leafCount\":${playlist.size}}]", 1)
        path == "/playlists/900" && method == "PUT" -> 200 to ""
        path == "/playlists/900" && method == "DELETE" -> 200 to ""
        path == "/playlists/900/items" && method == "GET" -> 200 to items(playlist.map { (entry, key) -> tracks.first { it.contains("\"ratingKey\":\"$key\"") }.dropLast(1) + ",\"playlistItemID\":$entry}" }, query)
        path == "/playlists/900/items" && method == "PUT" -> {
            playlist += (700L + playlist.size) to query["uri"]!!.substringAfterLast('/')
            200 to ""
        }
        path.matches(Regex("/playlists/900/items/\\d+")) && method == "DELETE" -> {
            playlist.removeAll { it.first == path.substringAfterLast('/').toLong() }
            200 to ""
        }
        path.matches(Regex("/playlists/900/items/\\d+/move")) -> {
            val entry = playlist.first { it.first == path.split('/')[4].toLong() }
            playlist.remove(entry)
            val after = query["after"]?.toLong()
            playlist.add(if (after == null) 0 else playlist.indexOfFirst { it.first == after } + 1, entry)
            200 to ""
        }
        path == "/api/v2/pins" && method == "POST" -> 201 to """{"id":4242,"code":"AB12","authToken":null,"expiresIn":900}"""
        path == "/api/v2/pins/4242" -> 200 to """{"id":4242,"code":"AB12","authToken":${claimedToken?.let { "\"$it\"" } ?: "null"},"expiresIn":900}"""
        path == "/api/v2/resources" -> if (query["X-Plex-Token"] == "account-token" || headersToken == "account-token") 200 to resources() else 401 to ""
        else -> 404 to ""
    }

    private val headersToken: String? get() = requests.lastOrNull()?.headers?.get("x-plex-token")

    private fun resources() = """[
      {"name":"Home NAS","clientIdentifier":"$machineId","provides":"server","owned":true,"accessToken":"$token","connections":[
        {"uri":"https://relay.example:443","local":false,"relay":true},
        {"uri":"https://203-0-113-5.abc.plex.direct:32400","local":false,"relay":false},
        {"uri":"$base","local":true,"relay":false}]},
      {"name":"Living room TV","clientIdentifier":"tv-1","provides":"client,player","owned":true,"connections":[]}
    ]"""

    private fun reply(socket: Socket, status: Int, body: String) {
        val bytes = body.toByteArray()
        val type = when {
            body.startsWith("{") || body.startsWith("[") -> "application/json"
            body.endsWith("BYTES") -> "audio/mpeg"
            body == "PICTURE" -> "image/jpeg"
            else -> "text/plain"
        }
        val out = socket.getOutputStream()
        out.write("HTTP/1.1 $status X\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }
}
