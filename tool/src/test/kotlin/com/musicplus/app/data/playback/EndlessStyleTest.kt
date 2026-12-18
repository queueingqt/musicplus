package com.musicplus.app.data.playback

import com.musicplus.app.data.curation.Family
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EndlessStyleTest {
    private val a = Family.entries[0]
    private val b = Family.entries[1]

    @Test
    fun startsWithAnyGenre() {
        val s = EndlessStyle()
        assertNull(s.drawingFrom)
        assertNull(s.chosen.value)
        assertFalse(s.isHeld)
    }

    @Test
    fun theChoiceWinsOverASkipStyleAndClearingItLeavesTheSkipStyle() {
        val s = EndlessStyle()
        assertTrue(s.beginSwitch(a, nowMs = 0, settleMs = 100))
        assertEquals(a, s.drawingFrom, "moved to a style after skips")
        assertFalse(s.isHeld, "a skip style is not the person's choice")
        s.choose(b)
        assertEquals(b, s.drawingFrom)
        assertTrue(s.isHeld)
        s.clearChoice()
        assertEquals(a, s.drawingFrom)
        s.endStreak()
        assertNull(s.drawingFrom)
    }

    @Test
    fun oneSwitchAtATimeUntilItSettlesOrExpires() {
        val s = EndlessStyle()
        assertTrue(s.beginSwitch(a, nowMs = 1_000, settleMs = 500))
        assertFalse(s.beginSwitch(b, nowMs = 1_200, settleMs = 500), "still settling")
        assertEquals(a, s.drawingFrom, "the refused switch changed nothing")
        assertTrue(s.beginSwitch(b, nowMs = 1_500, settleMs = 500), "a stuck one expires on its own")
        s.endSwitch()
        assertTrue(s.beginSwitch(a, nowMs = 1_501, settleMs = 500), "settled: the next may start")
    }

    @Test
    fun resetForgetsEverything() {
        val s = EndlessStyle()
        s.choose(a)
        s.beginSwitch(b, 0, 100)
        s.reset()
        assertNull(s.drawingFrom)
        assertNull(s.chosen.value)
    }
}
