package com.musicplus.app.data.curation

import com.musicplus.app.data.AnalysisEntity
import com.musicplus.app.data.AnalysisFailedEntity
import com.musicplus.app.data.CurationDao
import com.musicplus.app.data.SkipEntity

/** One skip, as logged, with the inputs it was judged on and what the inference read from it (acted on or not). */
data class SkipRecord(
    val songId: String,
    val at: Long,
    val heardMs: Long,
    val durationMs: Long,
    val addedByEndless: Boolean,
    val energyStep: Double?,
    val familyCost: Double?,
    val hoursSinceHeard: Double?,
    val skipsInARow: Int,
    val weight: Double,
    val songPenalty: Double,
    val moodPenalty: Double,
    /** Whether the reading was applied to endless play's choices (the experimental setting was on) or only logged. */
    val acted: Boolean,
)

/**
 * The phone-local store for the music-curation work: what the audio of each song measured, and a log of skips. Tables of the main Room
 * database (see [CurationDao]), so they are backed up, cleared and migrated with the rest of the app's data. Nothing here leaves the
 * phone. Room runs these suspend calls off the main thread.
 *
 * Song ids are the scoped ids the rest of the app uses.
 */
class CurationStore(private val dao: CurationDao) {
    suspend fun analysisOf(ids: Collection<String>): Map<String, SongAnalysis> {
        val out = HashMap<String, SongAnalysis>()
        ids.toList().chunked(500).forEach { chunk ->
            dao.analyses(chunk).forEach { out[it.songId] = SongAnalysis(it.lufs, it.onset, it.centroid, it.crest) }
        }
        return out
    }

    suspend fun analysisOf(id: String): SongAnalysis? = analysisOf(listOf(id))[id]

    suspend fun saveAnalysis(id: String, a: SongAnalysis, method: String, now: Long) {
        dao.saveAnalysis(AnalysisEntity(id, a.lufs, a.onsetMean, a.centroidHz, a.crestDb, now, method))
        dao.clearFailure(id)
    }

    suspend fun saveFailure(id: String, reason: String, now: Long) = dao.saveFailure(AnalysisFailedEntity(id, now, reason))

    /** Of [ids], those with neither an analysis nor a failure recorded since [retryFailedBefore]: what is still worth analysing. */
    suspend fun unanalysed(ids: Collection<String>, retryFailedBefore: Long): List<String> {
        val have = HashSet<String>()
        ids.toList().chunked(500).forEach { chunk ->
            have += dao.analysedIds(chunk)
            have += dao.failedSince(retryFailedBefore, chunk)
        }
        return ids.filter { it !in have }
    }

    suspend fun analysedCount(): Int = dao.analysedCount()

    suspend fun logSkip(r: SkipRecord) = dao.logSkip(
        SkipEntity(
            songId = r.songId, at = r.at, heardMs = r.heardMs, durationMs = r.durationMs, byEndless = r.addedByEndless,
            energyStep = r.energyStep, familyCost = r.familyCost, hoursSinceHeard = r.hoursSinceHeard, inARow = r.skipsInARow,
            weight = r.weight, songPenalty = r.songPenalty, moodPenalty = r.moodPenalty, acted = r.acted,
        ),
    )

    /**
     * A song's standing penalty from past skips: each logged song-penalty decays with a half-life of [HALF_LIFE_DAYS], summed and capped
     * at [CAP]. The weights were fixed when the skips were logged; whether endless play uses this at all is the caller's choice.
     */
    suspend fun songPenalties(ids: Collection<String>, now: Long): Map<String, Double> {
        val out = HashMap<String, Double>()
        ids.toList().chunked(500).forEach { chunk ->
            dao.penalisingSkips(chunk).forEach {
                val days = ((now - it.at).coerceAtLeast(0L)) / 86_400_000.0
                out.merge(it.songId, it.songPenalty * Math.pow(0.5, days / HALF_LIFE_DAYS), Double::plus)
            }
        }
        return out.mapValues { it.value.coerceAtMost(CAP) }
    }

    companion object {
        const val HALF_LIFE_DAYS = 45.0
        const val CAP = 1.5
    }
}
