package io.proroom.app.core

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Small process-wide ring buffer log. Kept intentionally dependency free so it
 * is safe to call from any thread (HTTP handlers, job runners, UI bridge).
 */
object AppLog {

    private const val MAX_LINES = 1000
    private const val MAX_LINE = 4000

    private val lines = ArrayDeque<String>()
    private val lock = Any()
    private var logFile: File? = null
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(ctx: Context) {
        logFile = File(ctx.filesDir, "proroom.log")
        if (logFile!!.length() > 1_000_000) logFile!!.delete()
    }

    fun d(tag: String, msg: String) = write("D", tag, msg, null)
    fun i(tag: String, msg: String) = write("I", tag, msg, null)
    fun w(tag: String, msg: String) = write("W", tag, msg, null)

    fun e(tag: String, msg: String, t: Throwable? = null) = write("E", tag, msg, t)

    private fun write(level: String, tag: String, msg: String, t: Throwable?) {
        val body = buildString {
            append(stamp.format(Date()))
            append(' ').append(level).append('/').append(tag).append(": ").append(msg)
            if (t != null) {
                append(" | ").append(t.javaClass.simpleName).append(": ").append(t.message)
            }
        }.let { if (it.length > MAX_LINE) it.substring(0, MAX_LINE) + "..." else it }

        synchronized(lock) {
            lines.addLast(body)
            while (lines.size > MAX_LINES) lines.removeFirst()
            try {
                logFile?.appendText(body + "\n")
            } catch (_: Throwable) {
                // logging must never crash the caller
            }
        }
    }

    fun dump(limit: Int = 300, level: String? = null): String {
        synchronized(lock) {
            val snapshot = lines.toList()
            val filtered = if (level == null) snapshot else snapshot.filter { it.contains(" $level/") }
            return filtered.takeLast(limit).joinToString("\n")
        }
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
            try {
                logFile?.writeText("")
            } catch (_: Throwable) {
            }
        }
    }

    fun fileSize(): Long = try {
        logFile?.length() ?: 0L
    } catch (_: Throwable) {
        0L
    }
}
