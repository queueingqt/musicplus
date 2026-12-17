package com.musicplus.app.data.curation

import com.musicplus.app.data.AppGraph
import com.musicplus.app.data.AppLogger
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult

/** Key of the periodic library-measuring job. */
const val ANALYSIS_JOB_KEY = "analyze-library"

/**
 * The periodic job that measures the songs the phone holds, a bounded batch per run (see [AnalysisScanner]). Top-level `val` for the
 * SDK's KSP scan, like the other jobs. Goes through [AppGraph.from] so it shares the app's one scanner and store.
 */
@LightJob(ANALYSIS_JOB_KEY)
val analyzeLibrary: LightJobHandler = handler@{ lightContext, _ ->
    val graph = AppGraph.from(lightContext)
    val (done, remaining) = graph.analysisScanner.scanSome(BATCH)
    AppLogger.d("AnalysisJob", "measured $done, $remaining left")
    LightJobResult.Success(outputFilePath = null, message = null)
}

private const val BATCH = 6
