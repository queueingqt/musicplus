package com.musicplus.app.data

import com.thelightphone.sdk.LightConnectivity
import com.thelightphone.sdk.NetworkStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Writes every change of the phone's connection to the dev log: connected or not, Wi-Fi or not, metered or not, and how long the last
 * state lasted. Without it a failed request in the log cannot be told from "the phone had no signal" from "the VPN dropped": on
 * 2026-12-20 a 76 s download stall and a 22 s outage sat in the log with nothing around them to say which side failed. Read together
 * with the failures' own lines (a connect timeout while the log says "no connection" is the phone; one while it says "connected" is the
 * path to the server).
 *
 * The SDK reports three facts only (connected, Wi-Fi, metered); with a VPN up the active network is the tunnel, so "not Wi-Fi" can mean
 * cellular or a tunnel. It writes nothing in a release build (see [AppLogger]), and registers no callback there either.
 */
object NetworkLog {
    private const val TAG = "Network"

    fun start(scope: CoroutineScope, connectivity: LightConnectivity, enabled: Boolean) {
        if (!enabled) return
        scope.launch {
            var last: NetworkStatus? = null
            var lastAtMs = System.currentTimeMillis()
            connectivity.observeNetworkStatus().distinctUntilChanged().collect { now ->
                val at = System.currentTimeMillis()
                AppLogger.d(TAG, describe(last, now, at - lastAtMs))
                last = now
                lastAtMs = at
            }
        }
    }

    /** One line for a change from [before] (null at the start) to [now], [sinceMs] after the previous change. */
    internal fun describe(before: NetworkStatus?, now: NetworkStatus, sinceMs: Long): String {
        val state = when {
            !now.isConnected -> "NO CONNECTION"
            else -> "connected (${if (now.isWifi) "Wi-Fi" else "not Wi-Fi: cellular or a VPN tunnel"}, ${if (now.isMetered) "metered" else "unmetered"})"
        }
        return if (before == null) "connection at start: $state" else "connection changed to $state after ${sinceMs / 1000} s of: ${describeShort(before)}"
    }

    private fun describeShort(s: NetworkStatus) = if (!s.isConnected) "no connection" else "${if (s.isWifi) "Wi-Fi" else "not Wi-Fi"}, ${if (s.isMetered) "metered" else "unmetered"}"
}
