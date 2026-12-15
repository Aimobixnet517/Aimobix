package io.aimobix.vpn.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight, zero-permission local step-by-step trace recorder for VPN connection attempts.
 * Keeps the last [MAX_LINES] timestamped steps in memory (for the live on-screen glass trace pill),
 * extracts relevant diagnostic highlights from `.lantern/logs`, and persists a rolling copy to
 * `filesDir/connect_trace.txt` (capped at [MAX_FILE_BYTES]).
 */
object ConnectTrace {

    private const val MAX_LINES = 36
    private const val MAX_FILE_BYTES = 24 * 1024
    private const val TRACE_FILE_NAME = "connect_trace.txt"
    private const val LOG_TAIL_LINES = 10

    private val ERROR_OR_WARN_REGEX = Regex("level=(ERROR|WARN|FATAL)", RegexOption.IGNORE_CASE)
    private val NOISE_REGEX = Regex(
        "Connection owner not found|searchProcessInfo|inbound connection from 127\\.0\\.0\\.1|inbound/mixed\\[bypass-in\\]",
        RegexOption.IGNORE_CASE,
    )
    private val HIGHLIGHT_REGEX = Regex(
        "config|user-create|new.?user|kindling|fronted|domainfront|smart|proxyless|url.?test|auto.?select|tun-in|outbound/(?!direct)|dial|dns|timeout|deadline|error|warn|fail|403|404|429|500|502|503|x509|tls|handshake|eof|refused|reset|unreachable|no route|permission|no config",
        RegexOption.IGNORE_CASE,
    )

    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES + 4)
    private val attemptStartMs = AtomicLong(0L)

    @Volatile
    private var warmUpSummary: String = ""

    @Volatile
    private var traceFile: File? = null

    @Volatile
    private var lanternLogDir: File? = null

    private val _entries = MutableStateFlow<List<String>>(emptyList())
    val entries: StateFlow<List<String>> = _entries.asStateFlow()

    private val _lastStep = MutableStateFlow("")
    val lastStep: StateFlow<String> = _lastStep.asStateFlow()

    private val _attemptStartEpochMs = MutableStateFlow(0L)
    val attemptStartEpochMs: StateFlow<Long> = _attemptStartEpochMs.asStateFlow()

    private val _errorDiagnostics = MutableStateFlow("")
    val errorDiagnostics: StateFlow<String> = _errorDiagnostics.asStateFlow()

    fun attachStorage(filesDir: File, dataDir: File?) {
        traceFile = File(filesDir, TRACE_FILE_NAME)
        if (dataDir != null) {
            lanternLogDir = File(dataDir, ".lantern/logs")
        }
    }

    fun setWarmUpSummary(summary: String) {
        warmUpSummary = summary.replace('\n', ' ').trim().take(180)
    }

    fun startAttempt(label: String) {
        val now = System.currentTimeMillis()
        attemptStartMs.set(now)
        _attemptStartEpochMs.value = now
        _errorDiagnostics.value = ""
        synchronized(lock) {
            lines.clear()
            if (warmUpSummary.isNotBlank()) {
                appendLocked("prev warmUp: $warmUpSummary", now)
            }
            appendLocked(label, now)
        }
    }

    fun record(step: String) {
        val now = System.currentTimeMillis()
        if (attemptStartMs.get() == 0L) {
            attemptStartMs.set(now)
            _attemptStartEpochMs.value = now
        }
        synchronized(lock) {
            appendLocked(step, now)
        }
    }

    fun refreshErrorDiagnostics(): String {
        val highlights = readLanternErrorHighlights(maxLines = 12)
        _errorDiagnostics.value = highlights
        return highlights
    }

    fun clear() {
        attemptStartMs.set(0L)
        _attemptStartEpochMs.value = 0L
        _errorDiagnostics.value = ""
        synchronized(lock) {
            lines.clear()
            _entries.value = emptyList()
            _lastStep.value = ""
        }
        val f = traceFile
        if (f != null) {
            runCatching { if (f.exists()) f.delete() }
        }
    }

    fun formattedReport(includeLanternLogs: Boolean = true): String {
        val snapshot = synchronized(lock) { lines.toList() }
        val sb = StringBuilder()
        if (snapshot.isEmpty()) {
            sb.append("(no trace entries)")
        } else {
            snapshot.forEach { sb.appendLine(it) }
        }
        if (includeLanternLogs) {
            val diag = readLanternErrorHighlights(maxLines = 22)
            if (diag.isNotBlank()) {
                sb.appendLine("--- .lantern/logs ---")
                sb.append(diag)
            }
        }
        return sb.toString().trimEnd()
    }

    fun readLanternLogTail(maxLines: Int = LOG_TAIL_LINES): String {
        val dir = lanternLogDir ?: return ""
        return runCatching {
            if (!dir.exists() || !dir.isDirectory) return@runCatching ""
            val newest = dir.listFiles()
                ?.filter { it.isFile && it.length() > 0L }
                ?.maxByOrNull { it.lastModified() }
                ?: return@runCatching ""
            newest.readLines(Charsets.UTF_8)
                .takeLast(maxLines)
                .joinToString("\n") { it.take(240) }
        }.getOrDefault("")
    }

    fun readLanternErrorHighlights(maxLines: Int = 18): String {
        val dir = lanternLogDir ?: return ""
        return runCatching {
            if (!dir.exists() || !dir.isDirectory) return@runCatching ""
            val files = dir.listFiles()
                ?.filter { it.isFile && it.length() > 0L }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            val newest = files.firstOrNull() ?: return@runCatching ""
            val allLines = newest.readLines(Charsets.UTF_8)
            val window = allLines.takeLast(600)
            val errorLines = window.filter { ERROR_OR_WARN_REGEX.containsMatchIn(it) && !it.contains("user_messages", ignoreCase = true) }
            val dataPlaneLines = window.filter { line ->
                !NOISE_REGEX.containsMatchIn(line) &&
                    HIGHLIGHT_REGEX.containsMatchIn(line) &&
                    !line.contains("user_messages", ignoreCase = true) &&
                    !line.contains("race_transport.go", ignoreCase = true)
            }
            val errCount = allLines.count { it.contains("level=ERROR", ignoreCase = true) }
            val warnCount = allLines.count { it.contains("level=WARN", ignoreCase = true) }
            val header = "[${newest.name} ${newest.length()}B lines=${allLines.size} err=$errCount warn=$warnCount]"
            val picked = buildList {
                addAll(errorLines.takeLast((maxLines / 2).coerceAtLeast(4)))
                addAll(dataPlaneLines.takeLast(maxLines))
            }.distinct()
            val finalLines = if (picked.isNotEmpty()) {
                picked.takeLast(maxLines)
            } else {
                window.filterNot { NOISE_REGEX.containsMatchIn(it) }.takeLast(maxLines).ifEmpty { window.takeLast(6) }
            }
            (listOf(header) + finalLines.map { it.take(260) }).joinToString("\n")
        }.getOrDefault("")
    }

    private fun appendLocked(step: String, nowMs: Long) {
        val clean = step.replace('\n', ' ').trim().take(240)
        if (clean.isEmpty()) return
        val elapsed = (nowMs - attemptStartMs.get()).coerceAtLeast(0L)
        val entry = "+${elapsed}ms $clean"
        if (lines.size >= MAX_LINES) {
            lines.removeFirst()
        }
        lines.addLast(entry)
        _entries.value = lines.toList()
        _lastStep.value = clean
        persistLocked()
    }

    private fun persistLocked() {
        val f = traceFile ?: return
        runCatching {
            val content = lines.joinToString("\n")
            val trimmed = if (content.length > MAX_FILE_BYTES) {
                content.takeLast(MAX_FILE_BYTES)
            } else {
                content
            }
            f.writeText(trimmed, Charsets.UTF_8)
        }
    }
}
