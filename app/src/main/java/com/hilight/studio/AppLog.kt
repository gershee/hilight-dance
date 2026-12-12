package com.hilight.studio

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Bounded in-memory ring buffer of sanitized operational log lines.
 *
 * Kept purely local and never includes notification bodies, chat/contact names, accounts, or
 * track titles/artists so the user can safely copy and paste it into bug reports.
 */
class LogRingBuffer(val capacity: Int = DEFAULT_CAPACITY) {

    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val lock = Any()
    private val entries = ArrayDeque<String>(capacity)

    fun append(
        level: Char,
        tag: String,
        message: String,
        throwable: Throwable? = null,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(timestampMs))
        val safeTag = sanitize(tag, MAX_TAG_LEN).ifEmpty { "HiLight" }
        val safeMsg = sanitize(message, MAX_MESSAGE_LEN)
        val errSuffix = if (throwable != null) {
            val errMsg = throwable.message?.let { sanitize(it, MAX_ERROR_LEN) }.orEmpty()
            if (errMsg.isNotEmpty()) " (${throwable.javaClass.simpleName}: $errMsg)"
            else " (${throwable.javaClass.simpleName})"
        } else {
            ""
        }
        val line = "$ts $level/$safeTag: $safeMsg$errSuffix"
        synchronized(lock) {
            while (entries.size >= capacity) {
                entries.removeFirst()
            }
            entries.addLast(line)
        }
    }

    fun lines(): List<String> = synchronized(lock) { entries.toList() }

    fun dump(header: String? = null): String {
        val snapshot = lines()
        return buildString {
            if (!header.isNullOrBlank()) {
                append(header.trimEnd())
                append('\n')
            }
            if (snapshot.isEmpty()) {
                append("(no log entries yet)")
            } else {
                snapshot.forEachIndexed { index, line ->
                    if (index > 0) append('\n')
                    append(line)
                }
            }
        }
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    companion object {
        const val DEFAULT_CAPACITY = 300
        private const val MAX_TAG_LEN = 32
        private const val MAX_MESSAGE_LEN = 300
        private const val MAX_ERROR_LEN = 120

        internal fun sanitize(raw: String, maxLen: Int): String {
            if (raw.isEmpty() || maxLen <= 0) return ""
            val sb = StringBuilder(minOf(raw.length, maxLen))
            var lastWasSpace = true
            for (ch in raw) {
                if (sb.length >= maxLen) break
                val normalized = if (ch.code < 0x20 || ch.code == 0x7f) ' ' else ch
                if (normalized == ' ') {
                    if (!lastWasSpace) {
                        sb.append(' ')
                        lastWasSpace = true
                    }
                } else {
                    sb.append(normalized)
                    lastWasSpace = false
                }
            }
            return sb.toString().trim()
        }
    }
}

/**
 * Operational in-app logger backed by a 300-line [LogRingBuffer] and mirrored to `android.util.Log`.
 */
object AppLog {
    val buffer = LogRingBuffer(LogRingBuffer.DEFAULT_CAPACITY)

    fun d(tag: String, msg: String) {
        buffer.append('D', tag, msg)
        try {
            Log.d(tag, msg)
        } catch (_: RuntimeException) {
            // Local JVM unit tests stub android.util.Log to throw.
        }
    }

    fun i(tag: String, msg: String) {
        buffer.append('I', tag, msg)
        try {
            Log.i(tag, msg)
        } catch (_: RuntimeException) {
        }
    }

    fun w(tag: String, msg: String, t: Throwable? = null) {
        buffer.append('W', tag, msg, t)
        try {
            if (t != null) Log.w(tag, msg, t) else Log.w(tag, msg)
        } catch (_: RuntimeException) {
        }
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        buffer.append('E', tag, msg, t)
        try {
            if (t != null) Log.e(tag, msg, t) else Log.e(tag, msg)
        } catch (_: RuntimeException) {
        }
    }

    fun dump(
        appVersionName: String,
        appVersionCode: Int,
        sdkInt: Int,
        deviceModel: String,
    ): String {
        val safeVersion = LogRingBuffer.sanitize(appVersionName, 40).ifEmpty { "unknown" }
        val safeModel = LogRingBuffer.sanitize(deviceModel, 60).ifEmpty { "unknown" }
        val header = "HiLight Dance $safeVersion ($appVersionCode) · SDK $sdkInt · $safeModel · " +
            "last ${buffer.capacity} lines"
        return buffer.dump(header)
    }
}
