package com.musicplus.app.data.curation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VibeTest {
    @Test fun `genre strings land in the family the sources support`() {
        assertEquals(Family.ROCK, Vibe.familyOf("Heavy Metal"))
        assertEquals(Family.ROCK, Vibe.familyOf("Alternative Rock"))
        assertEquals(Family.SOPHISTICATED, Vibe.familyOf("Classical"))
        assertEquals(Family.SOPHISTICATED, Vibe.familyOf("Jazz"))
        assertEquals(Family.ROOTS, Vibe.familyOf("Country"))
        assertEquals(Family.ROOTS, Vibe.familyOf("Folk"))
        assertEquals(Family.URBAN, Vibe.familyOf("Hip-Hop"))
        assertEquals(Family.URBAN, Vibe.familyOf("Reggae"))
        assertEquals(Family.ELECTRONIC, Vibe.familyOf("Electronic"))
        assertEquals(Family.ELECTRONIC, Vibe.familyOf("Drum & Bass"))
        assertEquals(Family.POP, Vibe.familyOf("Pop"))
    }

    @Test fun `specific words beat general ones`() {
        assertEquals(Family.URBAN, Vibe.familyOf("Acid Jazz"))
        assertEquals(Family.ROOTS, Vibe.familyOf("Country Rock"))
        assertEquals(Family.POP, Vibe.familyOf("Soft Rock"))
        assertEquals(Family.ROCK, Vibe.familyOf("Power Pop"))
        assertEquals(Family.ROOTS, Vibe.familyOf("Rock & Roll"))
        assertEquals(Family.ELECTRONIC, Vibe.familyOf("Synth Pop"))
    }

    @Test fun `breakbeat, boom bap, deathcore, choral, classique and a bare indie are placed, and indie keeps the family of its other word`() {
        assertEquals(Family.ELECTRONIC, Vibe.familyOf("Breakbeat"))
        assertEquals(Family.URBAN, Vibe.familyOf("Boom Bap"))
        assertEquals(Family.ROCK, Vibe.familyOf("Deathcore"))
        assertEquals(Family.SOPHISTICATED, Vibe.familyOf("Choral"))
        assertEquals(Family.SOPHISTICATED, Vibe.familyOf("Classique"))
        assertEquals(Family.ROCK, Vibe.familyOf("Indie"))
        assertEquals(Family.ROOTS, Vibe.familyOf("Indie Folk"))
        assertEquals(Family.POP, Vibe.familyOf("Indie Pop"))
        assertEquals(Family.ELECTRONIC, Vibe.familyOf("Indie Electronic"))
    }

    @Test fun `genres no source supports have no family`() {
        assertNull(Vibe.familyOf(null))
        assertNull(Vibe.familyOf(""))
        assertNull(Vibe.familyOf("Other"))
        assertNull(Vibe.familyOf("K-Pop"))
    }

    @Test fun `family cost is zero inside a family, symmetric, and ranks the bridges the research found`() {
        for (a in Family.values()) { assertEquals(0.0, Vibe.familyCost(a, a)); for (b in Family.values()) assertEquals(Vibe.familyCost(a, b), Vibe.familyCost(b, a)) }
        assertTrue(Vibe.familyCost(Family.POP, Family.ROOTS) < Vibe.familyCost(Family.ROCK, Family.ELECTRONIC))
        assertTrue(Vibe.familyCost(Family.URBAN, Family.ELECTRONIC) < Vibe.familyCost(Family.SOPHISTICATED, Family.ELECTRONIC))
        assertEquals(0.5, Vibe.familyCost(Family.POP, Family.ROOTS), 1e-9)
        assertEquals(1.0, Vibe.familyCost(Family.ROCK, Family.SOPHISTICATED), 1e-9)
    }

    @Test fun `energy cost is free to the album median step and rises after the album percentiles`() {
        assertEquals(0.0, Vibe.energyCost(0.2)); assertEquals(0.0, Vibe.energyCost(-0.35))
        assertEquals(1.0, Vibe.energyCost(0.6), 1e-9)
        assertEquals(3.0, Vibe.energyCost(-0.94), 1e-9)
        assertTrue(Vibe.energyCost(1.5) > 3.0 + 3.0)
    }

    @Test fun `a measured song uses its measure and an unmeasured one its family's typical energy`() {
        val measured = SongVibe.of("Classical", SongAnalysis(-14.0, 0.2, 2000.0, 8.0))
        assertTrue(measured.measured && measured.energy!! > 0.5)
        val typical = SongVibe.of("Classical", null)
        assertEquals(Family.SOPHISTICATED.fallbackEnergy, typical.energy)
        val nothing = SongVibe.of("Other", null)
        assertNull(nothing.energy); assertEquals(0.0, nothing.energyOrNeutral)
    }

    @Test fun `normalization only ever turns songs down`() {
        assertEquals(1f, VolumeNormalization.volumeFor(null))
        assertEquals(1f, VolumeNormalization.volumeFor(-22.0)) // quieter than the target: untouched
        assertEquals(1f, VolumeNormalization.volumeFor(-16.0))
        assertEquals(0.5012f, VolumeNormalization.volumeFor(-10.0), 0.001f) // 6 dB over: -6 dB
        assertEquals(0.1f, VolumeNormalization.volumeFor(4.0), 0.001f) // 20 dB over
        assertEquals(1f, VolumeNormalization.volumeFor(Double.NaN))
    }
}
