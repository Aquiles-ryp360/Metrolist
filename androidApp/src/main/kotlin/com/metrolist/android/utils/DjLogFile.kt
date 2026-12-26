/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.utils

import com.metrolist.shared.crash.redactCrashReport
import com.metrolist.shared.playback.DjDiagnostics
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps the last [DjDiagnostics] lines of a debug build on disk, where they outlive logcat and the process. When [file] is
 * full it becomes the older of two, so together they never take more than twice [MAX_BYTES].
 */
class DjLogFile(
    directory: File,
) {
    private val file = File(directory, "dj-log.txt")
    private val older = File(directory, "dj-log-older.txt")
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "DjLogFile").apply { isDaemon = true } }

    fun write(line: String) {
        val now = LocalDateTime.now()
        writer.execute {
            runCatching {
                if (file.length() > MAX_BYTES) file.renameTo(older)
                file.appendText("${now.format(TIME)} $line\n")
            }
        }
    }

    /** Adds the trace of whatever ends the process, and lets the handler that was there before go on. */
    fun recordCrashes() {
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                write("the app crashed on ${thread.name}: ${redactCrashReport(error.stackTraceToString()).take(MAX_TRACE)}")
                writer.submit {}.get(500, TimeUnit.MILLISECONDS)
            }
            next?.uncaughtException(thread, error)
        }
    }

    private companion object {
        const val MAX_BYTES = 1024L * 1024
        const val MAX_TRACE = 16 * 1024
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
    }
}
