package com.musicplus.app.data.curation

import kotlin.math.pow

/**
 * What one skip of a song endless play added says, as evidence and never a verdict (REPORT.md section 7). Pure.
 *
 * No source separates "dislikes the song" from "wrong mood for now" from "heard it lately" from "browsing"; the weights here are a
 * design built from what the literature shows matters (skip timing, bursts, recency, context) and from how big the step into the song
 * was. They are starting values to be checked against real use, which is why the first thing this does is get logged.
 */
object SkipInference {
    /** The inputs one skip is judged on. */
    data class Skip(
        val heardMs: Long,
        val durationMs: Long,
        /** Energy change from the song before it to this one (signed; only the size matters here), or null when either is unknown. */
        val energyStep: Double?,
        /** [Vibe.familyCost] from the song before to this one, or null when either family is unknown. */
        val familyCost: Double?,
        /** Hours since this song was last heard before this play, or null if never. */
        val hoursSinceHeard: Double?,
        /** 1 for the first skip after a song that played through, 2 for the next in a row, and so on. */
        val skipsInARow: Int,
        /** Whether endless play added the song. A song the person chose says nothing about endless play's choices. */
        val addedByEndless: Boolean,
    )

    /** [weight] is how much of a verdict this skip is (0..1); the rest says how that is shared between the song and the mood. */
    data class Reading(val weight: Double, val songPenalty: Double, val moodPenalty: Double, val skipMode: Boolean)

    /** Heard time within these many seconds is an opening judged at once (full weight); until half the song it counts less; past half it is a reaction to something in the song. */
    const val QUICK_MS = 5_000L

    /** A song heard this recently is skipped for being repeated at least as likely as for being disliked. */
    const val RECENT_HOURS = 24.0

    /** Three skips in a row is "in a skipping mood": stop blaming individual songs. */
    const val SKIP_MODE_AT = 3

    /** The most a single skip adds to a song's standing penalty. */
    const val SONG_PENALTY_PER_SKIP = 0.6

    fun read(s: Skip): Reading {
        if (!s.addedByEndless || s.durationMs <= 0L) return Reading(0.0, 0.0, 0.0, false)
        val half = s.durationMs / 2.0
        val timing = when {
            s.heardMs <= QUICK_MS -> 1.0
            s.heardMs >= half -> 0.0
            // Between the quick window and half the song: from half a verdict falling to none.
            else -> 0.5 * (1.0 - (s.heardMs - QUICK_MS) / (half - QUICK_MS).coerceAtLeast(1.0))
        }
        val burst = 0.5.pow((s.skipsInARow - 1).coerceAtLeast(0))
        val weight = timing * burst
        val skipMode = s.skipsInARow >= SKIP_MODE_AT
        // Unknown step: share it evenly rather than guess one way.
        val share = if (s.energyStep == null && s.familyCost == null) 0.5 else Vibe.stepShare(s.energyStep ?: 0.0, s.familyCost ?: 0.0)
        val recentlyHeard = s.hoursSinceHeard != null && s.hoursSinceHeard < RECENT_HOURS
        val song = if (skipMode || recentlyHeard) 0.0 else weight * (1.0 - share) * SONG_PENALTY_PER_SKIP
        val mood = weight * share
        return Reading(weight, song, mood, skipMode)
    }
}
