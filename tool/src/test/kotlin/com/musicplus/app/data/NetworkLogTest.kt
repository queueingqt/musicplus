package com.musicplus.app.data

import com.thelightphone.sdk.NetworkStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NetworkLogTest {
    private val wifi = NetworkStatus(isConnected = true, isWifi = true, isMetered = false)
    private val cell = NetworkStatus(isConnected = true, isWifi = false, isMetered = true)
    private val none = NetworkStatus(isConnected = false, isWifi = false, isMetered = false)

    @Test
    fun theFirstLineSaysWhereItStarted() {
        assertEquals("connection at start: connected (Wi-Fi, unmetered)", NetworkLog.describe(null, wifi, 0))
    }

    @Test
    fun aDropSaysNoConnectionAndHowLongTheLastStateLasted() {
        val line = NetworkLog.describe(cell, none, 125_000)
        assertTrue("NO CONNECTION" in line && "after 125 s of: not Wi-Fi, metered" in line, line)
    }

    @Test
    fun aReturnNamesTheNewKind() {
        assertTrue("not Wi-Fi: cellular or a VPN tunnel" in NetworkLog.describe(none, cell, 22_000))
    }
}
