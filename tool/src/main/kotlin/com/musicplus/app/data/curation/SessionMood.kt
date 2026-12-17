package com.musicplus.app.data.curation

/**
 * What this listening session has said so far, from how songs ended (REPORT.md 7.3). Memory only: it starts fresh with each run of the
 * app and is never stored. Pure.
 *
 * - **[stepScale]** rises when skips of songs endless play added blamed the step into them (a mood reading), so the next suggestions take
 *   smaller steps; it relaxes with each song that plays through.
 * - **[skipsInARow]** counts skips of any song, since being in a skipping mood is about the person, not who chose the song.
 * - **[anchor]** is the last song let finish: when skipping a lot, suggestions go back toward it.
 */
class SessionMood {
    var stepScale = 1.0
        private set
    var skipsInARow = 0
        private set
    var anchor: SongVibe? = null
        private set

    val skipMode: Boolean get() = skipsInARow >= SkipInference.SKIP_MODE_AT

    /** A song played through. */
    fun onFinished(vibe: SongVibe?) {
        skipsInARow = 0
        if (vibe != null) anchor = vibe
        stepScale = 1.0 + (stepScale - 1.0) * RELAX
    }

    /** A song was skipped; [reading] is what [SkipInference] made of it (zeros for a song the person chose). Returns the skip's place in the run. */
    fun onSkipped(reading: SkipInference.Reading): Int {
        skipsInARow++
        stepScale = (stepScale + MOOD_STEP * reading.moodPenalty).coerceAtMost(MAX_SCALE)
        return skipsInARow
    }

    /** The run a skip about to be read would be in. */
    fun nextRun(): Int = skipsInARow + 1

    companion object {
        /** How much a full-weight mood reading widens the penalty on steps. */
        const val MOOD_STEP = 0.5
        const val MAX_SCALE = 2.5

        /** The widening left after one more song plays through. */
        const val RELAX = 0.8
    }
}
