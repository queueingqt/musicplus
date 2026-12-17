package com.musicplus.app.data.curation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkipSwitchTest {
    private val all = Family.entries

    @Test fun `two fast skips switch`() {
        val s = SkipSwitch.Streak()
        assertFalse(s.onSkip(2_000)); assertTrue(s.onSkip(1_000))
    }

    @Test fun `slower skips count half, so four are needed`() {
        val s = SkipSwitch.Streak()
        assertFalse(s.onSkip(10_000)); assertFalse(s.onSkip(20_000)); assertFalse(s.onSkip(25_000)); assertTrue(s.onSkip(8_000))
    }

    @Test fun `a fast and two slow skips add up`() {
        val s = SkipSwitch.Streak()
        assertFalse(s.onSkip(1_000)); assertFalse(s.onSkip(12_000)); assertTrue(s.onSkip(12_000))
    }

    @Test fun `a song heard for 30 seconds starts the count over`() {
        val s = SkipSwitch.Streak()
        assertFalse(s.onSkip(1_000)); assertFalse(s.onSkip(40_000)); assertFalse(s.onSkip(1_000)); assertTrue(s.onSkip(1_000))
    }

    @Test fun `the count starts again after a switch`() {
        val s = SkipSwitch.Streak()
        s.onSkip(1_000); assertTrue(s.onSkip(1_000))
        assertFalse(s.onSkip(1_000)); assertTrue(s.onSkip(1_000))
    }

    @Test fun `it moves to the nearest family by the research cost, never the current one`() {
        val roots = SkipSwitch.next(Family.ROOTS, emptySet(), all)!!
        assertTrue(roots != Family.ROOTS)
        assertEquals(Vibe.familyCost(Family.ROOTS, roots), all.filter { it != Family.ROOTS }.minOf { Vibe.familyCost(Family.ROOTS, it) })
    }

    @Test fun `it does not go back to a family already moved through in the streak`() {
        assertTrue(SkipSwitch.next(Family.ROOTS, setOf(Family.POP), all) !in setOf(Family.POP, Family.ROOTS))
    }

    @Test fun `it only considers the families the library has`() {
        assertEquals(Family.ELECTRONIC, SkipSwitch.next(Family.ROOTS, emptySet(), listOf(Family.ELECTRONIC, Family.ROOTS)))
        assertNull(SkipSwitch.next(Family.ROOTS, emptySet(), listOf(Family.ROOTS)))
        assertNull(SkipSwitch.next(Family.ROOTS, setOf(Family.POP), listOf(Family.ROOTS, Family.POP)))
    }

    @Test fun `when every style has been tried it starts the round again instead of sticking`() {
        val available = listOf(Family.ROOTS, Family.POP, Family.ROCK)
        val tried = HashSet<Family>()
        val first = SkipSwitch.advance(Family.ROOTS, tried, available)!!
        val second = SkipSwitch.advance(first, tried, available)!!
        assertEquals(setOf(Family.ROOTS, Family.POP, Family.ROCK), setOf(Family.ROOTS, first, second))
        val third = SkipSwitch.advance(second, tried, available)
        assertTrue(third != null && third != second, "it goes on to another style, not nowhere and not the one just skipped")
    }

    @Test fun `a library with one style has nowhere to go`() {
        assertNull(SkipSwitch.advance(Family.ROOTS, HashSet(), listOf(Family.ROOTS)))
    }
}
