package com.musicplus.app.data.curation

import kotlin.math.abs
import kotlin.random.Random

/**
 * A target that wanders along the chain of families (Sophisticated, Roots, Pop/Rock, Urban, Electronic), a little per song, so a long
 * session drifts through music instead of sitting in one family or jumping between them (simulation: every step stayed under 0.9 and
 * 4.8 of 5 families were visited per 200 songs at 0.1 per song; REPORT.md 6.3). It turns round at the ends and now and then at random.
 */
class Drift(start: Double, private val perSong: Double = 0.1, private val flip: Double = 0.04, private val random: Random = Random.Default) {
    private var position = start.coerceIn(0.0, 4.0)
    private var direction = if (random.nextBoolean()) 1 else -1

    fun next(): Double {
        position += direction * perSong
        if (position > 4.0) { position = 4.0; direction = -1 }
        if (position < 0.0) { position = 0.0; direction = 1 }
        if (random.nextDouble() < flip) direction = -direction
        return position
    }
}

/**
 * What matching a suggestion to the music before it takes into account: the song to follow ([start]), where the drift is heading, how
 * far this session's skips have made it want smaller steps ([stepScale], 1 = not at all), and the standing per-song skip penalties.
 * Pure data and arithmetic; see [com.musicplus.app.data.playback.Suggestions.pick] for how it enters the ranking.
 */
class VibeContext(
    /** The song the first pick follows (the last of the queue, or, when the person is skipping a lot, the last song they let finish). */
    val start: SongVibe?,
    private val drift: Drift?,
    private val stepScale: Double = 1.0,
    private val penalties: Map<String, Double> = emptyMap(),
) {
    /** The chain position the next pick should be heading for, moving on a little. */
    fun nextTarget(): Double? = drift?.next()

    fun songPenalty(songId: String): Double = penalties[songId] ?: 0.0

    /**
     * How badly [candidate] follows [before]: the family cost plus the energy step (both scaled by [stepScale]) plus a pull toward the
     * drift [target]. A song of unknown family or energy gets a mild fixed cost, so it can still be chosen but is not preferred.
     */
    fun cost(before: SongVibe?, candidate: SongVibe?, target: Double?): Double {
        val family = if (before?.family != null && candidate?.family != null) Vibe.familyCost(before.family, candidate.family) else UNKNOWN_FAMILY_COST
        val energy = if (before != null && candidate != null && (before.energy != null) && (candidate.energy != null)) {
            Vibe.energyCost(candidate.energy - before.energy)
        } else {
            UNKNOWN_ENERGY_COST
        }
        val pull = if (target != null && candidate?.family != null) PULL * abs(candidate.family.chain - target) else 0.0
        return stepScale * (family + energy) + pull
    }

    companion object {
        const val UNKNOWN_FAMILY_COST = 0.6
        const val UNKNOWN_ENERGY_COST = 0.5

        /** The drift's weight per chain position of distance; 1.2 in the simulation. */
        const val PULL = 1.2
    }
}
