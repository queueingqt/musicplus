package com.musicplus.app.data.curation

import com.musicplus.app.data.AppLogger
import com.musicplus.app.data.DownloadDao
import com.musicplus.app.data.DownloadStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Measures the songs the phone holds audio for (downloads and the phone's own music) and keeps the results in [CurationStore]. One song
 * at a time, one analysis at a time across the whole app, at background thread priority.
 *
 * It runs from two places: the periodic job ([scanSome], a bounded batch per run) and just in time for what is about to play
 * ([ensure]). The SDK hides the Android context, so it cannot ask whether the phone is charging; the periodic job's pace is the limit
 * instead, and the battery cost is not yet measured (REPORT.md section 5).
 */
class AnalysisScanner(
    private val store: CurationStore,
    private val downloads: DownloadDao,
    private val analyzer: SongAnalyzer = SongAnalyzer(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val one = Mutex()

    /** Analyses [songId] from [path] unless it already has a result; true when it has one afterwards. */
    suspend fun ensure(songId: String, path: String): Boolean {
        if (store.analysisOf(songId) != null) return true
        return one.withLock { if (store.analysisOf(songId) != null) true else analyse(songId, path) }
    }

    /** Up to [max] songs not yet measured, newest downloads first. Returns how many were measured and how many remain. */
    suspend fun scanSome(max: Int): Pair<Int, Int> {
        val files = downloads.getByStatus(DownloadStatus.COMPLETE).filter { !it.localFilePath.isNullOrEmpty() }
        val todo = store.unanalysed(files.map { it.songId }, retryFailedBefore = nowMs() - RETRY_FAILED_AFTER_MS)
        val byId = files.associateBy { it.songId }
        var done = 0
        for (id in todo.take(max)) {
            val path = byId[id]?.localFilePath ?: continue
            if (one.withLock { analyse(id, path) }) done++
        }
        return done to (todo.size - max).coerceAtLeast(0)
    }

    private suspend fun analyse(songId: String, path: String): Boolean = withContext(Dispatchers.Default) {
        val started = System.nanoTime()
        val previous = Thread.currentThread().priority
        Thread.currentThread().priority = Thread.MIN_PRIORITY
        try {
            when (val r = analyzer.analyze(path)) {
                is AnalyzeResult.Done -> {
                    store.saveAnalysis(songId, r.analysis, r.method, nowMs())
                    AppLogger.d(TAG, "measured $songId ${r.method}: ${"%.1f".format(r.analysis.lufs)} LUFS, energy ${"%.2f".format(EnergyIndex.of(r.analysis))} in ${(System.nanoTime() - started) / 1_000_000} ms")
                    true
                }
                is AnalyzeResult.Failed -> {
                    store.saveFailure(songId, r.reason, nowMs())
                    AppLogger.d(TAG, "could not measure $songId: ${r.reason}")
                    false
                }
            }
        } finally {
            Thread.currentThread().priority = previous
        }
    }

    companion object {
        private const val TAG = "AnalysisScanner"
        const val RETRY_FAILED_AFTER_MS = 7L * 24 * 3_600_000
    }
}
