package com.musicplus.app.data.curation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkipSwitchTest {
    private val all = Family.entries

    @Test fun `the song the third skip lands on is already in the new style`() {
        assertFalse(SkipSwitch.due(1)); assertTrue(SkipSwitch.due(2))
        assertFalse(SkipSwitch.due(3)); assertFalse(SkipSwitch.due(4)); assertTrue(SkipSwitch.due(5))
        assertFalse(SkipSwitch.due(0))
    }

    @Test fun `it moves to the nearest family by the research cost, never the current one`() {
        assertEquals(Family.POP, SkipSwitch.next(Family.ROOTS, emptySet(), all)) // roots-pop is the best bridge from roots
        assertEquals(Family.URBAN, SkipSwitch.next(Family.ELECTRONIC, emptySet(), all))
        assertEquals(Family.ROOTS, SkipSwitch.next(Family.SOPHISTICATED, emptySet(), all))
    }

    @Test fun `it does not go back to a family already moved through in the streak`() {
        assertTrue(SkipSwitch.next(Family.ROOTS, setOf(Family.POP), all) !in setOf(Family.POP, Family.ROOTS))
        val second = SkipSwitch.next(Family.POP, setOf(Family.ROOTS), all)
        assertTrue(second != Family.ROOTS && second != Family.POP)
    }

    @Test fun `it only considers the families the library has`() {
        assertEquals(Family.ELECTRONIC, SkipSwitch.next(Family.ROOTS, emptySet(), listOf(Family.ELECTRONIC, Family.ROOTS)))
        assertNull(SkipSwitch.next(Family.ROOTS, emptySet(), listOf(Family.ROOTS)))
        assertNull(SkipSwitch.next(Family.ROOTS, setOf(Family.POP), listOf(Family.ROOTS, Family.POP)))
    }
}
