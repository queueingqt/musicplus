package com.musicplus.app.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import java.io.File
import java.net.URLEncoder

/**
 * Everything needed to reach one Plex Media Server.
 *
 * [clientId] is who this phone says it is to Plex: a token is issued to one client identifier, so it is kept with the token and
 * never changes (see [PlexIdentity.newClientId]). [machineId] is the server's own id, which is what tells it apart from another
 * device at the same address; blank until it has been asked. [addresses] are the other ways the server advertised itself, tried
 * in turn when [baseUrl] stops answering (a server linked on the home network is reached away from home through another one).
 */
data class PlexConfig(
    val baseUrl: String,
    val token: String,
    val clientId: String,
    val machineId: String = "",
    val addresses: List<String> = emptyList(),
)

class PlexApiException(val code: Int, message: String) : Exception(message), ServerRefusal {
    /** A 400 (malformed) or 404 (not there); a 401 or 403 can clear when the token or permission does. */
    override val retryingCannotHelp: Boolean get() = code == 400 || code == 404
}

/** What this app says about itself to Plex (https://developer.plex.tv/pms/ lists these `X-Plex-*` headers; a client identifier and product are required). */
object PlexIdentity {
    /** One per linked server, minted when it is first signed in to and kept with its token. */
    fun newClientId(): String = "musicplus-" + java.util.UUID.randomUUID().toString()

    fun headers(clientId: String): List<Pair<String, String>> = listOf(
        "X-Plex-Client-Identifier" to clientId,
        "X-Plex-Product" to "Music+",
        "X-Plex-Version" to "1",
        "X-Plex-Platform" to "Android",
        "X-Plex-Device" to "Light Phone III",
        "X-Plex-Device-Name" to "Light Phone III",
    )
}

/**
 * Thin Plex Media Server client, the Plex-side twin of [SubsonicClient] and [JellyfinClient]: the request and auth machinery, kept
 * apart from [PlexApi]'s endpoint-level, scoped-id calls.
 *
 * Plex takes one token and every call presents it (as the `X-Plex-Token` header, or as a query parameter where only a URL can be
 * given, as for the player and for pictures). The same CIO engine as the other clients, for the same reason: a self-hosted server on
 * a LAN or tailnet is as likely to be plain `http://` as not.
 *
 * When the address stops answering and the server advertised others, they are tried in turn (each checked against the server's own
 * id, since a plain-http address on another network is whatever device holds it there) and the first that answers is used from then on.
 */
class PlexClient(
    private val config: PlexConfig,
    /** Told after every request whether the server could be reached — see [ServerReachability]. */
    onReachable: (Boolean) -> Unit = {},
    /** The engine, so a test can point this at a server of its own. */
    httpClient: HttpClient? = null,
) : java.io.Closeable {
    private val server = ServerHttp(httpClient ?: newJsonHttpClient(plexJson), onReachable)
    private val http: HttpClient get() = server.http
    private val identity = PlexIdentity.headers(config.clientId)

    @Volatile
    private var base: String = config.baseUrl.trimEnd('/')

    @Volatile
    private var machineId: String = config.machineId

    override fun close() = server.close()

    /** `path` on the server with [params] and the token and identity, for a request something other than this client sends (the player). */
    fun url(path: String, params: List<Pair<String, String>> = emptyList()): String =
        base + rooted(path) + "?" + query(params + identity + ("X-Plex-Token" to config.token))

    /**
     * Paths come from the server too (part keys, thumbs, lyric streams), and one without its leading slash would run into the
     * host (`@other.host/x`) and take the token there.
     */
    private fun rooted(path: String) = if (path.startsWith("/")) path else "/$path"

    private fun query(params: List<Pair<String, String>>) =
        params.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private suspend fun raw(
        path: String,
        params: List<Pair<String, String>>,
        method: HttpMethod,
        accept: String,
        withToken: Boolean = true,
        timeoutMs: Long = API_CALL_TIMEOUT_MS,
    ): HttpResponse = failingOver {
        server.send {
            request(base + rooted(path) + (if (params.isEmpty()) "" else "?" + query(params))) {
                this.method = method
                header("Accept", accept)
                identity.forEach { (k, v) -> header(k, v) }
                if (withToken) header("X-Plex-Token", config.token)
                timeout { requestTimeoutMillis = timeoutMs }
            }
        }
    }

    /** [block], and when the address did not answer and there are others, once more on the first of them that does. */
    private suspend fun <T> failingOver(block: suspend () -> T): T {
        try {
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!(e.isUnreachable() || e is ServerDownException) || config.addresses.isEmpty()) throw e
            val other = otherAddress() ?: throw e
            AppLogger.d(TAG, "Plex address stopped answering; moved to another it advertised")
            base = other
            return block()
        }
    }

    private suspend fun otherAddress(): String? = config.addresses
        .map { it.trimEnd('/') }
        .filter { it != base }
        .firstOrNull { answers(it) }

    /** Whether [address] is this server: `/identity` answers without a token, so the machine id is what says whose. */
    private suspend fun answers(address: String): Boolean = try {
        val response = http.request("$address/identity") {
            header("Accept", "application/json")
            identity.forEach { (k, v) -> header(k, v) }
            timeout { requestTimeoutMillis = PROBE_TIMEOUT_MS }
        }
        response.status.isSuccess() && isIdentityOf(response.bodyAsText(), machineId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    private fun check(response: HttpResponse, path: String): HttpResponse {
        if (!response.status.isSuccess()) throw PlexApiException(response.status.value, "Plex answered ${response.status.value} for ${path.substringBefore('?')}")
        return response
    }

    /** A decoded `MediaContainer`. */
    suspend fun container(path: String, params: List<Pair<String, String>> = emptyList(), method: HttpMethod = HttpMethod.Get): PlexContainer {
        val text = check(raw(path, params, method, JSON), path).bodyAsText()
        return if (text.isBlank()) PlexContainer() else plexJson.decodeFromString<PlexResponse>(text).container
    }

    /** A request whose answer is only yes or no: returns when the server took it, throws when it did not. */
    suspend fun send(path: String, params: List<Pair<String, String>> = emptyList(), method: HttpMethod = HttpMethod.Put) {
        check(raw(path, params, method, JSON), path)
    }

    /** A non-JSON document (a lyric file), as text. */
    suspend fun text(path: String): String = check(raw(path, emptyList(), HttpMethod.Get, "*/*"), path).bodyAsText()

    /** Raw bytes from a small binary endpoint (cover art). Never use this for a whole track: see [downloadToFile]. */
    suspend fun bytes(path: String, params: List<Pair<String, String>> = emptyList()): ByteArray =
        check(raw(path, params, HttpMethod.Get, "*/*"), path).bodyAsBytes()

    /** Streams [path]'s body straight to [destination]: see [streamToFile], shared with every backend. */
    suspend fun downloadToFile(path: String, destination: File, params: List<Pair<String, String>> = emptyList(), lease: FetchGate.Lease? = null) {
        failingOver {
            http.prepareRequest(base + rooted(path) + "?" + query(params + identity + ("X-Plex-Token" to config.token))) {
                method = HttpMethod.Get
            }.streamToFile(destination, lease, "downloadToFile($path)")
        }
    }

    /** Every item of a listing, following the pages to the end: Plex caps a big answer and says so through `totalSize`. */
    suspend fun allPages(path: String, params: List<Pair<String, String>>): List<PlexMetadata> {
        val items = mutableListOf<PlexMetadata>()
        var start = 0
        while (true) {
            val page = container(path, params + listOf("X-Plex-Container-Start" to start.toString(), "X-Plex-Container-Size" to PAGE_SIZE.toString()))
            items += page.metadata
            start += page.metadata.size
            if (page.metadata.isEmpty() || start >= (page.totalSize ?: page.size)) return items
        }
    }

    /** The server's own id, asked of `/identity` (which answers without a token) when it was not known. */
    suspend fun machineId(): String {
        if (machineId.isBlank()) machineId = container("/identity", emptyList(), HttpMethod.Get).machineIdentifier.orEmpty()
        return machineId
    }

    /** A cheap request that says whether the server is up and the token is still good: the library list needs both. */
    suspend fun ping(): Result<Unit> = checkLogin()

    /**
     * Whether the token is accepted, asked as a real signed-in question: `/identity` answers anyone, so it cannot tell a wrong
     * token from a right one. The library list is refused with 401 for a token the server does not know.
     */
    suspend fun checkLogin(): Result<Unit> = try {
        container("/library/sections")
        Result.success(Unit)
    } catch (e: PlexApiException) {
        Result.failure(e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(if (e.isUnreachable() || e is ServerDownException) e else PlexApiException(-1, "The server did not accept the token"))
    }

    companion object {
        private const val TAG = "PlexClient"
        private const val JSON = "application/json"
        private const val API_CALL_TIMEOUT_MS = 60_000L
        private const val PROBE_TIMEOUT_MS = 4_000L

        /** Items per request: one round trip on most libraries, and small enough that a track listing's media detail fits in memory. */
        const val PAGE_SIZE = 300
    }
}

/**
 * Whether an `/identity` answer is a Plex server's, and the one named [machineId] when that is known: a captive portal answers every
 * address with a page of its own.
 */
internal fun isIdentityOf(body: String, machineId: String): Boolean {
    val id = runCatching { plexJson.decodeFromString<PlexResponse>(body).container.machineIdentifier }.getOrNull()
    return !id.isNullOrBlank() && (machineId.isBlank() || id == machineId)
}
