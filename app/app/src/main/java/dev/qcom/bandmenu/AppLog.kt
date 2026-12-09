package dev.qcom.bandmenu

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLog {
    @Volatile
    var debugEnabled = false

    private const val MAX_LOG_LEN = 3800
    internal const val MAX_KEEP_LINE_CHARS = 4096
    internal const val MAX_TOTAL_CHARS = 2 * 1024 * 1024
    private const val MAX_LINES = 4000
    private const val MAX_TRACE_FRAMES = 8

    private val lines = ArrayDeque<String>()
    private var totalChars = 0
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private fun keep(level: Char, tag: String, msg: String, tr: Throwable? = null) {
        val cappedMsg = if (msg.length <= MAX_KEEP_LINE_CHARS) {
            msg
        } else {
            msg.substring(0, MAX_KEEP_LINE_CHARS) + "… (truncated, ${msg.length} chars)"
        }
        val detail = tr?.let { formatThrowable(it) } ?: ""
        synchronized(lines) {
            val entry = "${time.format(Date())} $level $tag: $cappedMsg$detail"
            while (lines.isNotEmpty() && (lines.size >= MAX_LINES || totalChars + entry.length > MAX_TOTAL_CHARS)) {
                totalChars -= lines.removeFirst().length
            }
            lines.addLast(entry)
            totalChars += entry.length
        }
    }

    private fun formatThrowable(tr: Throwable): String {
        val sb = StringBuilder()
        sb.append(" (${tr.javaClass.simpleName}: ${tr.message})")
        val frames = tr.stackTrace
        val limit = minOf(frames.size, MAX_TRACE_FRAMES)
        for (i in 0 until limit) {
            sb.append("\n    at ").append(frames[i])
        }
        val cause = tr.cause
        if (cause != null && cause !== tr) {
            sb.append("\n  Caused by: ${cause.javaClass.simpleName}: ${cause.message}")
        }
        return sb.toString()
    }

    /** The kept lines from this app run, oldest first. */
    fun text(): String = synchronized(lines) { lines.joinToString("\n") }

    fun lineCount(): Int = synchronized(lines) { lines.size }

    fun clear() {
        synchronized(lines) {
            lines.clear()
            totalChars = 0
        }
    }

    /**
     * [keep] false: logcat only, for lines repeated every second (Network page
     * polling) that would push startup and action logs out of the in-app buffer.
     */
    fun d(tag: String, msg: String, keep: Boolean = true) {
        if (!debugEnabled) return
        if (keep) keep('D', tag, msg)
        if (msg.length <= MAX_LOG_LEN) {
            Log.d(tag, msg)
        } else {
            var idx = 0
            while (idx < msg.length) {
                val end = minOf(idx + MAX_LOG_LEN, msg.length)
                Log.d(tag, msg.substring(idx, end))
                idx = end
            }
        }
    }

    fun e(tag: String, msg: String) {
        keep('E', tag, msg)
        Log.e(tag, msg)
    }

    fun e(tag: String, msg: String, tr: Throwable) {
        keep('E', tag, msg, tr)
        Log.e(tag, msg, tr)
    }

    fun w(tag: String, msg: String) {
        keep('W', tag, msg)
        Log.w(tag, msg)
    }

    fun w(tag: String, msg: String, tr: Throwable) {
        keep('W', tag, msg, tr)
        Log.w(tag, msg, tr)
    }

    fun i(tag: String, msg: String) {
        keep('I', tag, msg)
        if (msg.length <= MAX_LOG_LEN) {
            Log.i(tag, msg)
        } else {
            var idx = 0
            while (idx < msg.length) {
                val end = minOf(idx + MAX_LOG_LEN, msg.length)
                Log.i(tag, msg.substring(idx, end))
                idx = end
            }
        }
    }
}
