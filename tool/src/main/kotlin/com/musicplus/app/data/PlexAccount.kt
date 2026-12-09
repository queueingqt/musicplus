package com.musicplus.app.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer

/** A server on the account, with the addresses it advertises (best first) and the token to use with it. */
data class PlexServerChoice(
    val name: String,
    val machineId: String,
    val token: String,
    val owned: Boolean,
    val addresses: List<String>,
)

/**
 * Signing in to Plex the way Plex's own TV apps do (https://support.plex.tv/articles/203395277-connect-app-to-your-plex-account/):
 * plex.tv hands out a four-character code, the person types it at plex.tv/link on any other device, and the token that comes back
 * lists the account's servers with every address each advertises. Neither a password nor a server address is typed on the phone.
 *
 * Not the `strong=true` form of the code: that is a long random string for apps that open a browser themselves, and plex.tv/link
 * takes only the short code a person can read off a screen (checked against the live service).
 */
class PlexAccount(
    /** The identifier the code is asked for under, which the token is then issued to: `PlexIdentity.newClientId()`, kept with the server afterwards. */
    private val clientId: String,
    private val plexTv: String = "https://plex.tv",
    private val http: HttpClient = newJsonHttpClient(plexJson),
) : java.io.Closeable {

    override fun close() = http.close()

    private suspend fun call(method: HttpMethod, path: String, token: String? = null): String {
        val response = http.request("$plexTv$path") {
            this.method = method
            header("Accept", "application/json")
            PlexIdentity.headers(clientId).forEach { (k, v) -> header(k, v) }
            if (token != null) header("X-Plex-Token", token)
            timeout { requestTimeoutMillis = CALL_TIMEOUT_MS }
        }
        if (!response.status.isSuccess()) throw PlexApiException(response.status.value, "plex.tv answered ${response.status.value}")
        return response.bodyAsText()
    }

    /** Asks for a code to show. */
    suspend fun requestPin(): Result<PlexPin> = attempt { plexJson.decodeFromString<PlexPin>(call(HttpMethod.Post, "/api/v2/pins")) }

    /** The token once the code has been claimed, null while it has not. */
    suspend fun claimedToken(pin: PlexPin): Result<String?> =
        attempt { plexJson.decodeFromString<PlexPin>(call(HttpMethod.Get, "/api/v2/pins/${pin.id}")).authToken?.takeIf { it.isNotBlank() } }

    /**
     * Polls until the code is claimed or [timeoutMs] runs out (cancel the caller when the screen goes). Plex expires a code after
     * [PlexPin.expiresIn] seconds (fifteen minutes, as served), so the caller stops well short of that and offers a new one.
     */
    suspend fun awaitToken(pin: PlexPin, intervalMs: Long = POLL_INTERVAL_MS, timeoutMs: Long = (pin.expiresIn ?: DEFAULT_PIN_SECONDS) * 1000L - SAFETY_MS): String? {
        var waited = 0L
        while (waited < timeoutMs) {
            delay(intervalMs)
            waited += intervalMs
            claimedToken(pin).getOrNull()?.let { return it }
        }
        return null
    }

    /** Every Plex Media Server on the account, with its addresses best first. A 401 means the token is no good. */
    suspend fun servers(token: String): Result<List<PlexServerChoice>> = attempt {
        val resources = plexJson.decodeFromString(ListSerializer(PlexResource.serializer()), call(HttpMethod.Get, "/api/v2/resources?includeHttps=1&includeRelay=1", token))
        resources.filter { "server" in it.provides.split(',') }.map { r ->
            PlexServerChoice(
                name = r.name, machineId = r.clientIdentifier,
                // A server shared with the account is reached with its own token, not the account's.
                token = r.accessToken?.takeIf { it.isNotBlank() } ?: token,
                owned = r.owned, addresses = ranked(r),
            )
        }
    }

    /** What a server's addresses are, probed with `/identity` (which needs no token): the best-ranked one that answers as this server. Null when none does. */
    suspend fun firstReachable(choice: PlexServerChoice): String? = firstReachable(choice.addresses, choice.machineId, http, clientId)

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    companion object {
        private const val CALL_TIMEOUT_MS = 20_000L
        const val POLL_INTERVAL_MS = 2_000L
        private const val DEFAULT_PIN_SECONDS = 900
        private const val SAFETY_MS = 60_000L
        private const val QUICK_PROBE_MS = 3_000L

        /** Local addresses first, then direct ones, the relay last (it is slow and metered). */
        internal fun ranked(resource: PlexResource): List<String> =
            resource.connections.sortedWith(compareBy({ !it.local }, { it.relay })).map { it.uri.trimEnd('/') }.filter { it.isNotBlank() }.distinct()

        /**
         * From any one place some of a server's addresses lead nowhere, and tried in turn each of those has to time out before the
         * next is asked. So all are probed at once with a short limit, the ranking still deciding which wins, and only when none
         * answers that fast (a slow link) do they get a patient pass in turn.
         */
        internal suspend fun firstReachable(addresses: List<String>, machineId: String, http: HttpClient, clientId: String): String? {
            suspend fun answers(address: String, patientMs: Long?): Boolean = try {
                val body = http.request("$address/identity") {
                    header("Accept", "application/json")
                    PlexIdentity.headers(clientId).forEach { (k, v) -> header(k, v) }
                    timeout { requestTimeoutMillis = patientMs ?: QUICK_PROBE_MS }
                }.let { if (it.status.isSuccess()) it.bodyAsText() else null }
                body != null && isIdentityOf(body, machineId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            val quick = coroutineScope {
                val probes = addresses.map { a -> async { withTimeoutOrNull(QUICK_PROBE_MS) { answers(a, null) } == true } }
                val winner = addresses.indices.firstOrNull { probes[it].await() }
                probes.forEach { it.cancel() }
                winner
            }
            if (quick != null) return addresses[quick]
            return addresses.firstOrNull { answers(it, PATIENT_PROBE_MS) }
        }

        private const val PATIENT_PROBE_MS = 15_000L
    }
}
