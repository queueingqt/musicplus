package com.musicplus.app

/** [ms] as m:ss (a song's position or length, the sleep timer's time left); never negative. */
fun formatClock(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}
