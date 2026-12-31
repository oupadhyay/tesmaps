package com.tesmaps.telemetry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * One JSONL file per session in [dir]. All file work runs on its own thread, because the callers are the threads that
 * carry the video. Every line passes [privacy] first.
 *
 * Disk writes are buffered (16 KB) and flushed at most once every [FLUSH_INTERVAL_MS] (10 s) or immediately on
 * critical lifecycle events, explicit [flush], [fileForExport], and [stop], cutting flash wakeups by >=10x.
 */
class SessionLog(
    private val dir: File,
    private val privacy: PrivacyFilter,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxFileBytes: Long = 20L * 1024 * 1024,
    private val onError: (Throwable) -> Unit = {},
) {
    private val disk = Executors.newSingleThreadExecutor { Thread(it, "tesmaps-log").apply { isDaemon = true } }

    // Used only on the disk thread.
    private var file: File? = null
    private var writer: BufferedWriter? = null
    private var writtenBytes = 0L
    private var lastFlushMs = 0L
    private var dirty = false
    private var summary = SessionSummary()
    private val lineBuf = StringBuilder(1024)
    private var charBuf = CharArray(1024)

    internal val diskFlushCount = AtomicLong(0L)

    fun start() {
        val startedAt = now()
        onDisk { open(startedAt) }
    }

    private fun open(startedAt: Long) {
        close(startedAt)
        dir.mkdirs()
        cleanOldFormat()
        summarizeInterrupted()
        val next = newFile(stamp(startedAt))
        file = next
        writer = next.bufferedWriter(bufferSize = WRITE_BUFFER_BYTES)
        writtenBytes = 0
        lastFlushMs = startedAt
        dirty = false
        summary = SessionSummary()
        prune()
    }

    fun append(line: JsonObject) {
        val atMs = now()
        onDisk { write(line, atMs) }
    }

    /** Ends the session with its summary line. */
    fun stop() {
        val atMs = now()
        onDisk { close(atMs) }
    }

    /** The current session, or the last one. A session that still runs gets a summary up to now. */
    fun fileForExport(): File? {
        val atMs = now()
        return disk.submit<File?> {
            if (writer != null) {
                if (summary.hasPageData) {
                    writeLine(summary.toJson(atMs, partial = true), atMs, forceFlush = true)
                } else {
                    flushWriter(atMs)
                }
            }
            file?.takeIf(File::exists) ?: sessions().lastOrNull()
        }.get(5, TimeUnit.SECONDS)
    }

    /** Waits until everything so far is on disk. */
    fun flush() {
        val atMs = now()
        disk.submit {
            runCatching { flushWriter(atMs) }.onFailure(onError)
        }.get(5, TimeUnit.SECONDS)
    }

    private fun onDisk(work: () -> Unit) {
        disk.execute { runCatching(work).onFailure(onError) }
    }

    private fun write(line: JsonObject, atMs: Long) {
        if (writer == null) return
        val clean = privacy.clean(line)
        summary.add(clean)
        // A very long session keeps only its summary from here on.
        if (writtenBytes < maxFileBytes) {
            writeLine(clean, atMs, forceFlush = isCriticalEvent(clean))
        } else if (dirty) {
            flushWriter(atMs)
        }
    }

    private fun writeLine(line: JsonObject, atMs: Long, forceFlush: Boolean = false) {
        val out = writer ?: return
        lineBuf.setLength(0)
        appendJsonElement(lineBuf, line)
        lineBuf.append('\n')
        val len = lineBuf.length
        if (charBuf.size < len) charBuf = CharArray(maxOf(len, charBuf.size * 2))
        lineBuf.getChars(0, len, charBuf, 0)
        out.write(charBuf, 0, len)
        writtenBytes += len
        dirty = true
        if (forceFlush || writtenBytes >= maxFileBytes || atMs - lastFlushMs >= FLUSH_INTERVAL_MS) {
            flushWriter(atMs)
        }
    }

    private fun flushWriter(atMs: Long) {
        val out = writer ?: return
        if (!dirty) return
        out.flush()
        lastFlushMs = atMs
        dirty = false
        diskFlushCount.incrementAndGet()
    }

    private fun isCriticalEvent(line: JsonObject): Boolean {
        val kind = (line["kind"] as? JsonPrimitive)?.contentOrNull ?: return false
        if (kind != "event") return false
        val event = (line["event"] as? JsonPrimitive)?.contentOrNull ?: return false
        return event in CRITICAL_EVENTS
    }

    private fun close(atMs: Long) {
        if (writer == null) return
        try {
            writeLine(summary.toJson(atMs), atMs, forceFlush = true)
        } finally {
            writer?.close()
            writer = null
            dirty = false
        }
    }

    private fun sessions(): List<File> =
        dir.listFiles { f -> f.name.startsWith(PREFIX) && f.name.endsWith(SUFFIX) }.orEmpty().sortedBy { it.name }

    private fun prune() = sessions().dropLast(MAX_SESSIONS).forEach { it.delete() }

    /** Android can end the app without a word. Only the newest file can lack its summary. */
    private fun summarizeInterrupted() {
        val last = sessions().lastOrNull() ?: return
        val summary = SessionSummary()
        var complete = false
        last.useLines { lines ->
            for (text in lines) {
                val line = parse(text) ?: continue
                complete = isSummary(line)
                summary.add(line)
            }
        }
        if (!complete) last.appendText("\n${summary.toJson(last.lastModified())}\n")
    }

    private fun isSummary(line: JsonObject) =
        (line["kind"] as? JsonPrimitive)?.contentOrNull == "session_summary" && "partial" !in line

    /** Versions before 0.3 stored client addresses and the last touch position. Keeps the numbers, removes those. */
    private fun cleanOldFormat() {
        dir.listFiles { f -> f.name.startsWith(OLD_PREFIX) && f.name.endsWith(SUFFIX) }.orEmpty().forEach { old ->
            val clean = File(dir, "cleaning.tmp")
            val summary = SessionSummary()
            clean.bufferedWriter(bufferSize = WRITE_BUFFER_BYTES).use { out ->
                old.useLines { lines ->
                    lines.mapNotNull(::parse).map(privacy::clean).forEach {
                        summary.add(it)
                        out.write(it.toString())
                        out.write('\n'.code)
                    }
                }
                out.write(summary.toJson(old.lastModified()).toString())
                out.write('\n'.code)
            }
            val stamp = old.name.removePrefix(OLD_PREFIX).removePrefix("export-").removeSuffix(SUFFIX)
            if (clean.renameTo(newFile(stamp))) old.delete()
        }
    }

    private fun newFile(stamp: String): File = generateSequence(1) { it + 1 }
        .map { File(dir, if (it == 1) "$PREFIX$stamp$SUFFIX" else "$PREFIX$stamp-$it$SUFFIX") }
        .first { !it.exists() }

    private fun parse(text: String): JsonObject? = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()

    private fun stamp(ms: Long): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(ms))

    companion object {
        const val MAX_SESSIONS = 20
        const val PREFIX = "tesmaps-session-"
        const val FLUSH_INTERVAL_MS = 10_000L
        private const val WRITE_BUFFER_BYTES = 16 * 1024
        private const val OLD_PREFIX = "tesmaps-phase0-"
        private const val SUFFIX = ".jsonl"
        private val CRITICAL_EVENTS = setOf(
            "session_start",
            "session_stop",
            "stopped_without_car",
            "wt_error",
            "encoder_error",
            "web_server_error",
            "thermal_governor",
            "tuning",
        )

        private const val HEX_DIGITS = "0123456789abcdef"

        internal fun appendJsonElement(sb: StringBuilder, element: JsonElement) {
            when (element) {
                is JsonPrimitive -> {
                    if (element.isString) appendQuotedString(sb, element.content)
                    else sb.append(element.content)
                }
                is JsonObject -> {
                    sb.append('{')
                    var first = true
                    for (entry in element.entries) {
                        if (!first) sb.append(',')
                        first = false
                        appendQuotedString(sb, entry.key)
                        sb.append(':')
                        appendJsonElement(sb, entry.value)
                    }
                    sb.append('}')
                }
                is JsonArray -> {
                    sb.append('[')
                    for (i in 0 until element.size) {
                        if (i > 0) sb.append(',')
                        appendJsonElement(sb, element[i])
                    }
                    sb.append(']')
                }
            }
        }

        private fun appendQuotedString(sb: StringBuilder, s: String) {
            sb.append('"')
            var lastCopied = 0
            val len = s.length
            for (i in 0 until len) {
                val c = s[i]
                if (c == '"' || c == '\\' || c.code < 0x20) {
                    if (i > lastCopied) sb.append(s, lastCopied, i)
                    when (c) {
                        '"' -> sb.append("\\\"")
                        '\\' -> sb.append("\\\\")
                        '\b' -> sb.append("\\b")
                        '\u000C' -> sb.append("\\f")
                        '\n' -> sb.append("\\n")
                        '\r' -> sb.append("\\r")
                        '\t' -> sb.append("\\t")
                        else -> {
                            sb.append("\\u00")
                            sb.append(HEX_DIGITS[(c.code ushr 4) and 0xF])
                            sb.append(HEX_DIGITS[c.code and 0xF])
                        }
                    }
                    lastCopied = i + 1
                }
            }
            if (lastCopied < len) sb.append(s, lastCopied, len)
            sb.append('"')
        }
    }
}
