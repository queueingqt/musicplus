package com.musicplus.app.data

import com.musicplus.app.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * File-based error and debug log, independent of Logcat, for test and dev builds only: pullable with `adb run-as` from a debuggable build.
 * A release build (what Light builds and signs, and what people run) writes no log, keeps no file and installs no crash handler: every
 * function here returns at once when [BuildConfig.DEBUG] is false. Light's tool guidelines allow no collecting
 * of user data, and a log of server names, ids and stack traces kept on the phone for no one's benefit is that.
 *
 * Where it does run, it also captures an uncaught crash. Rotates past MAX_LOG_BYTES or MAX_LOG_AGE_MS, whichever comes first, keeping
 * [KEPT_GENERATIONS] older files (app.log.1 is the newest of them), so the log can't grow unbounded or go stale. About 20 MB in all, which
 * at this app's ~3 MB a day is a week or two: the 2 MB it used to keep (one file of 1 MB, one prior) was 4 to 13 days and had already
 * lost the evidence of a freeze by the time it was looked at.
 *
 * [init] must run once, as early as possible in the process — see AppGraph.build(), the first thing any screen touches.
 */
object AppLogger {
    private const val MAX_LOG_BYTES = 5_000_000L
    private const val KEPT_GENERATIONS = 3
    private val MAX_LOG_AGE_MS = TimeUnit.DAYS.toMillis(7)
    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val lock = ReentrantLock()

    /** True only in a test or dev build: see the class doc. A constant, so a release build has none of the code below. */
    private val available = BuildConfig.DEBUG

    /** For work done only to build a log line (reading a folder, say): a release build skips it. */
    val isOn: Boolean get() = available

    @Volatile private var logFile: File? = null
    @Volatile private var installed = false

    fun init(filesDir: File) {
        if (!available || installed) return
        installed = true

        val dir = File(filesDir, "logs").apply { mkdirs() }
        logFile = File(dir, "app.log")

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { writeSync("FATAL", "Uncaught exception on ${thread.name}", throwable) }
            previousHandler?.uncaughtException(thread, throwable)
        }
        writeSync("INFO", "AppLogger installed", null)
    }

    fun d(tag: String, message: String) {
        if (!available) return
        writeSync("DEBUG", "$tag: $message", null)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        if (!available) return
        writeSync("ERROR", "$tag: $message", throwable)
    }

    private fun writeSync(level: String, message: String, throwable: Throwable?) {
        val file = logFile ?: return
        lock.withLock {
            runCatching {
                rotateIfNeeded(file)
                file.appendText("${timestampFormat.format(Date())} $level $message\n")
                if (throwable != null) {
                    val sw = StringWriter()
                    throwable.printStackTrace(PrintWriter(sw))
                    file.appendText("$sw\n")
                }
            }
        }
    }

    private fun rotateIfNeeded(file: File) {
        if (!file.exists()) return
        if (file.length() > MAX_LOG_BYTES || isStale(file)) {
            // app.log.3 goes, .2 becomes .3, .1 becomes .2, and the log that was written becomes .1.
            File(file.parentFile, "app.log.$KEPT_GENERATIONS").delete()
            for (n in KEPT_GENERATIONS - 1 downTo 1) File(file.parentFile, "app.log.$n").renameTo(File(file.parentFile, "app.log.${n + 1}"))
            file.renameTo(File(file.parentFile, "app.log.1"))
        }
    }

    // Logs from a device that's been sitting unopened for a while aren't
    // useful context for a fresh crash — rotate them out the same as an
    // oversized log, rather than letting old content linger indefinitely.
    private fun isStale(file: File): Boolean {
        val createdAtMs = runCatching {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).creationTime().toMillis()
        }.getOrNull() ?: return false
        return System.currentTimeMillis() - createdAtMs > MAX_LOG_AGE_MS
    }
}
