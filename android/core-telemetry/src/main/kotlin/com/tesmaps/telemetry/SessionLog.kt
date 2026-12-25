package com.tesmaps.telemetry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One JSONL file per session in [dir]. All file work runs on its own thread, because the callers are the threads that
 * carry the video. Every line passes [privacy] first.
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
    private var summary = SessionSummary()

    fun start() {
        val startedAt = now()
        onDisk { open(startedAt) }
    }

    private fun open(startedAt: Long) {
        close()
        dir.mkdirs()
        cleanOldFormat()
        summarizeInterrupted()
        val next = newFile(stamp(startedAt))
        file = next
        writer = next.bufferedWriter()
        writtenBytes = 0
        summary = SessionSummary()
        prune()
    }

    fun append(line: JsonObject) = onDisk { write(line) }

    /** Ends the session with its summary line. */
    fun stop() = onDisk { close() }

    /** The current session, or the last one. A session that still runs gets a summary up to now. */
    fun fileForExport(): File? {
        onDisk { if (writer != null && summary.hasPageData) writeLine(summary.toJson(now(), partial = true)) }
        return disk.submit<File?> { file?.takeIf(File::exists) ?: sessions().lastOrNull() }.get(5, TimeUnit.SECONDS)
    }

    /** Waits until everything so far is on disk. */
    fun flush() {
        disk.submit {}.get(5, TimeUnit.SECONDS)
    }

    private fun onDisk(work: () -> Unit) {
        disk.execute { runCatching(work).onFailure(onError) }
    }

    private fun write(line: JsonObject) {
        if (writer == null) return
        val clean = privacy.clean(line)
        summary.add(clean)
        // A very long session keeps only its summary from here on.
        if (writtenBytes < maxFileBytes) writeLine(clean)
    }

    private fun writeLine(line: JsonObject) {
        val out = writer ?: return
        val text = line.toString()
        out.write(text)
        out.write("\n")
        out.flush()
        writtenBytes += text.length + 1
    }

    private fun close() {
        if (writer == null) return
        try {
            writeLine(summary.toJson(now()))
        } finally {
            writer?.close()
            writer = null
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
        line["kind"]?.toString() == "\"session_summary\"" && "partial" !in line

    /** Versions before 0.3 stored client addresses and the last touch position. Keeps the numbers, removes those. */
    private fun cleanOldFormat() {
        dir.listFiles { f -> f.name.startsWith(OLD_PREFIX) && f.name.endsWith(SUFFIX) }.orEmpty().forEach { old ->
            val clean = File(dir, "cleaning.tmp")
            val summary = SessionSummary()
            clean.bufferedWriter().use { out ->
                old.useLines { lines ->
                    lines.mapNotNull(::parse).map(privacy::clean).forEach {
                        summary.add(it)
                        out.write("$it\n")
                    }
                }
                out.write("${summary.toJson(old.lastModified())}\n")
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
        private const val OLD_PREFIX = "tesmaps-phase0-"
        private const val SUFFIX = ".jsonl"
    }
}
