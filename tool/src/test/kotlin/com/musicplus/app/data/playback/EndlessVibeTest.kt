package com.musicplus.app.data.playback

import com.musicplus.app.Track
import com.musicplus.app.data.curation.Drift
import com.musicplus.app.data.curation.Family
import com.musicplus.app.data.curation.SongVibe
import com.musicplus.app.data.curation.Vibe
import com.musicplus.app.data.curation.VibeContext
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Endless play with vibe matching: the behaviour the simulation (REPORT.md 6.3) promised, run on the real [Suggestions.pick]. */
class EndlessVibeTest {
    private fun track(id: String, artist: String = id) = Track(
        id = id, title = id, albumId = null, albumName = null, artistId = artist, artistName = artist, trackNumber = null,
        durationSec = 200, coverArtId = null, isFavorite = false, downloadStatus = null, localFilePath = null,
    )

    /** A library of 300 songs spread over all families with their typical energies plus noise. */
    private fun library(seed: Int): List<Candidate> {
        val rnd = Random(seed)
        return (0 until 300).map { i ->
            val f = Family.values()[i % Family.values().size]
            Candidate(track("s$i", "artist${i / 3}"), SuggestionTier.LOCAL, vibe = SongVibe(f, f.fallbackEnergy + (rnd.nextDouble() - 0.5) * 0.9, true))
        }
    }

    private fun session(withVibe: Boolean, seed: Int, songs: Int = 120): List<SongVibe> {
        val rnd = Random(seed)
        val lib = library(seed)
        val byId = lib.associateBy { it.track.id }
        val queue = ArrayList<Track>().also { it += lib[rnd.nextInt(lib.size)].track }
        val drift = Drift(byId.getValue(queue[0].id).vibe!!.family!!.chain, random = Random(seed + 1))
        while (queue.size < songs) {
            val ctx = if (withVibe) VibeContext(byId.getValue(queue.last().id).vibe, drift) else null
            val picks = Suggestions.pick(lib, queue, queue.takeLast(25).mapTo(HashSet()) { it.id }, 5, { true }, random = rnd, vibe = ctx)
            queue += picks
        }
        return queue.map { byId.getValue(it.id).vibe!! }
    }

    @Test fun `matching removes the big jumps a shuffle makes and still travels through families`() {
        var shuffleBig = 0; var vibeBig = 0; var steps = 0; var families = 0
        for (seed in 1..10) {
            val a = session(false, seed); val b = session(true, seed)
            a.zipWithNext { x, y -> if (abs(y.energy!! - x.energy!!) > 0.94) shuffleBig++ }
            b.zipWithNext { x, y -> steps++; if (abs(y.energy!! - x.energy!!) > 0.94) vibeBig++ }
            families += b.mapNotNull { it.family }.toSet().size
        }
        assertTrue(shuffleBig > 5 * (vibeBig + 1), "shuffle $shuffleBig big steps, matched $vibeBig of $steps")
        assertTrue(families / 10.0 >= 3.5, "matched sessions visited ${families / 10.0} families on average")
    }

    @Test fun `without a vibe context the ranking is exactly what it was`() {
        val lib = library(5).map { it.copy(vibe = null) }
        val a = Suggestions.pick(lib, listOf(track("q")), emptySet(), 5, { true }, random = Random(9))
        val b = Suggestions.pick(lib, listOf(track("q")), emptySet(), 5, { true }, random = Random(9), vibe = null)
        assertEquals(a, b)
    }

    @Test fun `a song with a standing skip penalty ranks below an otherwise equal one`() {
        val f = Family.POP
        val good = Candidate(track("good", "x"), SuggestionTier.LOCAL, vibe = SongVibe(f, 0.2, true))
        val bad = Candidate(track("bad", "y"), SuggestionTier.LOCAL, vibe = SongVibe(f, 0.2, true))
        val ctx = VibeContext(SongVibe(f, 0.2, true), null, 1.0, mapOf("bad" to 1.5))
        val picked = Suggestions.pick(listOf(bad, good), emptyList(), emptySet(), 1, { true }, random = Random(0), vibe = ctx)
        assertEquals("good", picked.single().id)
    }

    @Test fun `a widened step scale makes the same big step cost more`() {
        val calm = SongVibe(Family.POP, 0.0, true); val loud = SongVibe(Family.POP, 0.8, true)
        val normal = VibeContext(calm, null, 1.0).cost(calm, loud, null)
        val wide = VibeContext(calm, null, 2.0).cost(calm, loud, null)
        assertEquals(2 * normal, wide, 1e-9)
        assertTrue(normal > Vibe.energyCost(0.5))
    }
}
