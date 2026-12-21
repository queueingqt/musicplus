package com.musicplus.app.data.playback

import com.musicplus.app.data.ServerScope
import java.io.File

/**
 * What is on the phone for one song, in one log line: every file in [dirs] that belongs to it (finished copy, half-written `.part`,
 * download), with its size, age and whether it can be read. A player error says only `ERROR_CODE_IO_UNSPECIFIED`, and the cause under
 * it never reaches the app (the SDK keeps the error's code name and drops the exception), so the state of the file at that moment
 * is the evidence there is: a copy that is missing, empty, still growing or just replaced explains an I/O error a name cannot.
 */
object SongFileReport {
    fun of(songId: String, dirs: List<File>, nowMs: Long = System.currentTimeMillis()): String {
        val prefix = ServerScope.fileKey(songId)
        val lines = dirs.map { dir ->
            // The name must be the key followed by a separator: an id that is the start of another song's key must not match it.
            val found = dir.listFiles { f -> f.name.startsWith("$prefix-") || f.name.startsWith("$prefix.") }.orEmpty().sortedBy { it.name }
            if (found.isEmpty()) "${dir.name}: none"
            else found.joinToString("; ", prefix = "${dir.name}: ") { f ->
                val age = (nowMs - f.lastModified()) / 1000
                "${f.name.removePrefix(prefix)} ${f.length()} B, modified ${age}s ago, ${if (f.canRead()) "readable" else "NOT readable"}"
            }
        }
        return lines.joinToString(" | ")
    }
}
