package com.musicplus.app.data.curation

/**
 * What endless play does when the person skips several songs in a row: it moves on to a different style, the nearest one that has not
 * just been skipped through. "Nearest" is [Vibe.familyCost] (the research's measure of which families sit together), so a skipping streak
 * in Folk & Country goes to Pop before it goes to Electronic. Pure.
 */
object SkipSwitch {
    /** Skips in a row that make endless play move to another style, and again after each further this many. */
    const val SKIPS_PER_SWITCH = 3

    /**
     * Whether the skip just seen, which made the run [run] long, is the one after which endless play should change style. That is the
     * second of each three: the song now playing is the third the person will skip, and the one that skip lands on is what they will
     * actually hear and may stop on, so it must already be in the new style (they cannot know what is queued).
     */
    fun due(run: Int): Boolean = run > 0 && run % SKIPS_PER_SWITCH == SKIPS_PER_SWITCH - 1

    /**
     * The style to move to from [current]: the cheapest family in [available] that is not [current] and has not been [tried] already
     * in this run; null when there is none (the whole library has been gone through). Ties go to the one nearer on the chain, then to the lower family.
     */
    fun next(current: Family, tried: Set<Family>, available: Collection<Family>): Family? =
        available.filter { it != current && it !in tried }
            .minWithOrNull(compareBy({ Vibe.familyCost(current, it) }, { kotlin.math.abs(current.chain - it.chain) }, { it.ordinal }))
}
