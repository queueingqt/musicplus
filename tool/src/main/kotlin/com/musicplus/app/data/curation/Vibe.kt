package com.musicplus.app.data.curation

import kotlin.math.abs

/**
 * The six genre families endless play moves between, from the research in `design-2026-12-17/REPORT.md` (section 2): Rentfrow et al. 2011
 * (Table 4 and its report of six earlier factor analyses). The research supports which genres belong together and which families
 * bridge to which, not a graded distance, so the cost matrix below is the "how often are the two NOT grouped" figure derived there,
 * rescaled to 0.5 (best bridge) .. 1.0 (never grouped).
 */
enum class Family(val chain: Double, val fallbackEnergy: Double) {
    /** Classical, jazz, blues, opera, swing. */
    SOPHISTICATED(0.0, -0.55),
    /** Country, folk, bluegrass, singer-songwriter, Celtic, world. */
    ROOTS(1.0, 0.13),
    /** Rock, metal, punk, alternative. Attaches to the chain at Pop. */
    ROCK(2.0, 0.27),
    /** Pop, soft rock, adult contemporary, soul-as-mellow, soundtrack. */
    POP(2.0, 0.20),
    /** Rap, hip hop, reggae, funk, Latin, R&B. */
    URBAN(3.0, 0.29),
    /** Electronica, house, techno, dance, ambient. */
    ELECTRONIC(4.0, 0.53),
}

/** What the person sees for a family on endless play's start screen. */
val Family.label: String
    get() = when (this) {
        Family.SOPHISTICATED -> "Classical & Jazz"
        Family.ROOTS -> "Folk & Country"
        Family.ROCK -> "Rock"
        Family.POP -> "Pop"
        Family.URBAN -> "Hip-hop & R&B"
        Family.ELECTRONIC -> "Electronic"
    }

object Vibe {
    /** Words in a genre string (lower case, matched as substrings) and the family they put it in. The first matching row wins, so the specific ones come first. */
    private val KEYWORDS: List<Pair<Family, List<String>>> = listOf(
        // Rows Rentfrow et al. 2011 (Table 4) place against the obvious word: rock-n-roll and country rock are Campestral, soft rock Mellow, power pop Intense.
        Family.ROOTS to listOf("country rock", "rock-n-roll", "rock'n'roll", "rock and roll", "rock & roll", "rockabilly"),
        Family.POP to listOf("soft rock", "adult contemporary", "quiet storm"),
        Family.ROCK to listOf("power pop"),
        Family.ELECTRONIC to listOf("electro", "techno", "house", "trance", "dubstep", "drum and bass", "drum & bass", "dnb", "edm", "dance", "ambient", "new age", "downtempo", "chill", "idm", "synth", "breakbeat"),
        Family.ROCK to listOf("metal", "deathcore", "punk", "hardcore", "grunge", "alternative", "indie rock", "hard rock", "classic rock", "rock", "goth", "ska", "emo", "post-"),
        Family.URBAN to listOf("hip hop", "hip-hop", "hiphop", "rap", "reggae", "funk", "latin", "salsa", "bossa", "samba", "r&b", "rnb", "soul", "acid jazz", "boom bap", "dancehall", "afrobeat", "reggaeton"),
        Family.ROOTS to listOf("country", "bluegrass", "folk", "americana", "singer", "celtic", "world", "roots", "acoustic", "gospel"),
        Family.SOPHISTICATED to listOf("classical", "classique", "choral", "opera", "baroque", "orchestra", "symphon", "chamber", "piano", "jazz", "blues", "swing", "big band", "vocal"),
        Family.POP to listOf("pop", "soft rock", "adult", "easy listening", "soundtrack", "score", "disco", "oldies"),
        // Last on purpose: a bare "indie" is a scene more than a sound, so "Indie Folk", "Indie Pop" and "Indie Electronic" keep the family their other word gives. Rock is the judgement call.
        Family.ROCK to listOf("indie"),
    )

    /** Genres no study the families come from covers; they stay unplaced rather than be guessed into a family (REPORT.md 2.4). */
    private val UNSUPPORTED = setOf("k-pop", "kpop", "j-pop", "jpop", "lo-fi", "lofi", "lo-fi beats", "other", "unknown", "none", "misc", "various")

    /** The family a genre string belongs to, or null when it says nothing a source supports (empty, "other", "unknown", K-pop, lo-fi, ...). */
    fun familyOf(genre: String?): Family? {
        val g = genre?.trim()?.lowercase().orEmpty()
        if (g.isEmpty() || g in UNSUPPORTED) return null
        for ((family, words) in KEYWORDS) if (words.any { it in g }) return family
        return null
    }

    // Mean over cross-family genre pairs of (1 - share of studies that grouped them): REPORT.md 2.3(c). ROCK is the most isolated.
    private val RAW = mapOf(
        pair(Family.ROCK, Family.SOPHISTICATED) to 1.00, pair(Family.ROCK, Family.ROOTS) to 1.00, pair(Family.ROCK, Family.URBAN) to 1.00,
        pair(Family.ROCK, Family.ELECTRONIC) to 1.00, pair(Family.ROCK, Family.POP) to 0.96,
        pair(Family.SOPHISTICATED, Family.ROOTS) to 0.80, pair(Family.SOPHISTICATED, Family.URBAN) to 0.97,
        pair(Family.SOPHISTICATED, Family.ELECTRONIC) to 0.96, pair(Family.SOPHISTICATED, Family.POP) to 0.91,
        pair(Family.ROOTS, Family.URBAN) to 0.94, pair(Family.ROOTS, Family.ELECTRONIC) to 0.86, pair(Family.ROOTS, Family.POP) to 0.75,
        pair(Family.URBAN, Family.ELECTRONIC) to 0.81, pair(Family.URBAN, Family.POP) to 0.86, pair(Family.ELECTRONIC, Family.POP) to 0.93,
    )

    private fun pair(a: Family, b: Family) = if (a.ordinal <= b.ordinal) a to b else b to a

    /** 0 inside a family; 0.5 (the best bridge) to 1.0 (families no study put together) between families. */
    fun familyCost(a: Family, b: Family): Double {
        if (a == b) return 0.0
        val raw = RAW.getValue(pair(a, b))
        return 0.5 + 0.5 * (raw - 0.75) / 0.25
    }

    /**
     * What an energy step costs: free up to [FREE_STEP], then rising. The three anchors are the median, 75th and 90th percentile of the
     * step between consecutive tracks of released albums (a human curator's choices) in the same units, 0.35 / 0.60 / 0.94 (REPORT.md 6.2).
     * Starting values to tune by ear, not findings.
     */
    const val FREE_STEP = 0.35
    const val MILD_STEP = 0.60
    const val STRONG_STEP = 0.94

    fun energyCost(step: Double): Double {
        val d = abs(step)
        return when {
            d <= FREE_STEP -> 0.0
            d <= MILD_STEP -> (d - FREE_STEP) / (MILD_STEP - FREE_STEP)
            d <= STRONG_STEP -> 1.0 + 2.0 * (d - MILD_STEP) / (STRONG_STEP - MILD_STEP)
            else -> 3.0 + 6.0 * (d - STRONG_STEP)
        }
    }

    /** How far, 0..1, a transition was a "big step": by energy against [STRONG_STEP], or by families no study put together. Used to decide whether a skip blames the mood or the song. */
    fun stepShare(energyStep: Double, familyCost: Double): Double {
        val byEnergy = (abs(energyStep) / STRONG_STEP).coerceIn(0.0, 1.0)
        val byFamily = if (familyCost >= 0.9) 1.0 else ((familyCost - 0.5).coerceAtLeast(0.0) / 0.4).coerceIn(0.0, 1.0) * 0.6
        return maxOf(byEnergy, byFamily)
    }
}

/** What endless play knows of one song for the purpose of matching vibes: its family (from its album's genre) and its energy (measured, or the family's typical value). */
data class SongVibe(val family: Family?, val energy: Double?, val measured: Boolean) {
    val energyOrNeutral: Double get() = energy ?: family?.fallbackEnergy ?: 0.0

    companion object {
        fun of(genre: String?, analysis: SongAnalysis?): SongVibe {
            val family = Vibe.familyOf(genre)
            return when {
                analysis != null -> SongVibe(family, EnergyIndex.of(analysis), measured = true)
                family != null -> SongVibe(family, family.fallbackEnergy, measured = false)
                else -> SongVibe(null, null, measured = false)
            }
        }
    }
}
