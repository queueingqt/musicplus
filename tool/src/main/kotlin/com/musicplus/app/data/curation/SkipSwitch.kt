package com.musicplus.app.data.curation

/**
 * What endless play does when the person skips several songs in a row: it moves on to a different style, the nearest one that has not
 * just been skipped through. "Nearest" is [Vibe.familyCost] (the research's measure of which families sit together), so a skipping streak
 * in Folk & Country goes to Pop before it goes to Electronic. Pure.
 */
object SkipSwitch {
    /** A skip this early is a full skip; one between this and [LISTENED_MS] counts [SLOW_WEIGHT]; a song heard longer starts the count over. */
    const val FAST_MS = 5_000L
    const val LISTENED_MS = 30_000L
    const val SLOW_WEIGHT = 0.5

    /** The count at which endless play changes style: two fast skips, or four slower ones. After it the next skip lands in the new style. */
    const val SWITCH_AT = 2.0

    /**
     * Counts skips for the style switch. A quick skip says "not this" and counts fully; a later one may only be about that song and counts
     * half. The switch is due once the count reaches [SWITCH_AT] (the person's next skip is then the one that lands in the new style, which
     * they cannot know is coming), after which the count starts again for a streak that goes on. Pure.
     */
    class Streak {
        var count = 0.0
            private set

        /** A song was skipped after [heardMs]; true when endless play should change style now. */
        fun onSkip(heardMs: Long): Boolean {
            if (heardMs >= LISTENED_MS) { count = 0.0; return false }
            count += if (heardMs < FAST_MS) 1.0 else SLOW_WEIGHT
            if (count < SWITCH_AT) return false
            count = 0.0
            return true
        }

        fun reset() { count = 0.0 }
    }

    /**
     * The style to move to from [current]: the cheapest family in [available] that is not [current] and has not been [tried] already
     * in this run; null when there is none (the whole library has been gone through). Ties go to the one nearer on the chain, then to the lower family.
     */
    fun next(current: Family, tried: Set<Family>, available: Collection<Family>): Family? =
        available.filter { it != current && it !in tried }
            .minWithOrNull(compareBy({ Vibe.familyCost(current, it) }, { kotlin.math.abs(current.chain - it.chain) }, { it.ordinal }))

    /**
     * Moves on from [current]: marks it and the style chosen in [tried], and returns the chosen style. When every style in [available] has
     * been tried, [tried] is cleared and the round starts again (from [current], which is not chosen again at once), so a person who
     * rejects everything is not left stuck. Null only when the library has no style but [current].
     */
    fun advance(current: Family, tried: MutableSet<Family>, available: Collection<Family>): Family? {
        tried += current
        val next = next(current, tried, available) ?: run {
            tried.clear()
            tried += current
            next(current, tried, available)
        } ?: return null
        tried += next
        return next
    }
}
