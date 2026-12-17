package com.musicplus.app.data.curation

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
 * The phone-local store for the music-curation work: what the audio of each song measured, and a log of skips. Its own small SQLite
 * file (opened from a [File]: the SDK hides the Android context), deliberately apart from the main Room database: no schema migration of the user's library for an experiment. Nothing here leaves
 * the phone. Calls run on the IO dispatcher.
 *
 * Song ids are the scoped ids the rest of the app uses.
 */
class CurationStore(private val file: File) {
    private val db: SQLiteDatabase by lazy {
        SQLiteDatabase.openOrCreateDatabase(file, null).also { create(it) }
    }

    private fun create(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS analysis (songId TEXT PRIMARY KEY, lufs REAL NOT NULL, onset REAL NOT NULL, centroid REAL NOT NULL, " +
                "crest REAL NOT NULL, analyzedAt INTEGER NOT NULL, method TEXT NOT NULL)",
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS analysis_failed (songId TEXT PRIMARY KEY, at INTEGER NOT NULL, reason TEXT NOT NULL)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS skips (id INTEGER PRIMARY KEY AUTOINCREMENT, songId TEXT NOT NULL, at INTEGER NOT NULL, heardMs INTEGER NOT NULL, " +
                "durationMs INTEGER NOT NULL, byEndless INTEGER NOT NULL, energyStep REAL, familyCost REAL, hoursSinceHeard REAL, " +
                "inARow INTEGER NOT NULL, weight REAL NOT NULL, songPenalty REAL NOT NULL, moodPenalty REAL NOT NULL, acted INTEGER NOT NULL)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS skips_song ON skips(songId)")
    }

    suspend fun analysisOf(ids: Collection<String>): Map<String, SongAnalysis> = withContext(Dispatchers.IO) {
        val out = HashMap<String, SongAnalysis>()
        ids.chunked(500).forEach { chunk ->
            db.rawQuery(
                "SELECT songId, lufs, onset, centroid, crest FROM analysis WHERE songId IN (${chunk.joinToString(",") { "?" }})",
                chunk.toTypedArray(),
            ).use { c -> while (c.moveToNext()) out[c.getString(0)] = SongAnalysis(c.getDouble(1), c.getDouble(2), c.getDouble(3), c.getDouble(4)) }
        }
        out
    }

    suspend fun analysisOf(id: String): SongAnalysis? = analysisOf(listOf(id))[id]

    suspend fun saveAnalysis(id: String, a: SongAnalysis, method: String, now: Long) = withContext(Dispatchers.IO) {
        db.insertWithOnConflict(
            "analysis", null,
            ContentValues().apply {
                put("songId", id); put("lufs", a.lufs); put("onset", a.onsetMean); put("centroid", a.centroidHz)
                put("crest", a.crestDb); put("analyzedAt", now); put("method", method)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        db.delete("analysis_failed", "songId = ?", arrayOf(id))
        Unit
    }

    suspend fun saveFailure(id: String, reason: String, now: Long) = withContext(Dispatchers.IO) {
        db.insertWithOnConflict(
            "analysis_failed", null,
            ContentValues().apply { put("songId", id); put("at", now); put("reason", reason) },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        Unit
    }

    /** Of [ids], those with neither an analysis nor a failure recorded since [retryFailedBefore]: what is still worth analysing. */
    suspend fun unanalysed(ids: Collection<String>, retryFailedBefore: Long): List<String> = withContext(Dispatchers.IO) {
        val have = HashSet<String>()
        ids.chunked(500).forEach { chunk ->
            val marks = chunk.joinToString(",") { "?" }
            db.rawQuery("SELECT songId FROM analysis WHERE songId IN ($marks)", chunk.toTypedArray()).use { c -> while (c.moveToNext()) have += c.getString(0) }
            db.rawQuery(
                "SELECT songId FROM analysis_failed WHERE at >= ? AND songId IN ($marks)",
                arrayOf(retryFailedBefore.toString()) + chunk,
            ).use { c -> while (c.moveToNext()) have += c.getString(0) }
        }
        ids.filter { it !in have }
    }

    suspend fun analysedCount(): Int = withContext(Dispatchers.IO) {
        db.rawQuery("SELECT COUNT(*) FROM analysis", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    suspend fun logSkip(r: SkipRecord) = withContext(Dispatchers.IO) {
        db.insert(
            "skips", null,
            ContentValues().apply {
                put("songId", r.songId); put("at", r.at); put("heardMs", r.heardMs); put("durationMs", r.durationMs)
                put("byEndless", if (r.addedByEndless) 1 else 0); put("energyStep", r.energyStep); put("familyCost", r.familyCost)
                put("hoursSinceHeard", r.hoursSinceHeard); put("inARow", r.skipsInARow); put("weight", r.weight)
                put("songPenalty", r.songPenalty); put("moodPenalty", r.moodPenalty); put("acted", if (r.acted) 1 else 0)
            },
        )
        Unit
    }

    /**
     * A song's standing penalty from past skips: each logged song-penalty decays with a half-life of [HALF_LIFE_DAYS], summed and capped
     * at [CAP]. The weights were fixed when the skips were logged; whether endless play uses this at all is the caller's choice.
     */
    suspend fun songPenalties(ids: Collection<String>, now: Long): Map<String, Double> = withContext(Dispatchers.IO) {
        val out = HashMap<String, Double>()
        ids.chunked(500).forEach { chunk ->
            db.rawQuery(
                "SELECT songId, at, songPenalty FROM skips WHERE songPenalty > 0 AND songId IN (${chunk.joinToString(",") { "?" }})",
                chunk.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    val days = ((now - c.getLong(1)).coerceAtLeast(0L)) / 86_400_000.0
                    out.merge(c.getString(0), c.getDouble(2) * Math.pow(0.5, days / HALF_LIFE_DAYS), Double::plus)
                }
            }
        }
        out.mapValues { it.value.coerceAtMost(CAP) }
    }

    companion object {
        const val HALF_LIFE_DAYS = 45.0
        const val CAP = 1.5
    }
}
