package io.aimobix.vpn.service

import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.LogLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Step-by-step connection trace recorder forwarding every event automatically into [AppLog].
 * Hardened for zero UI lag:
 *  - Tail-seeking `readLanternErrorHighlights()` reads at most 96 KB (O(1), <2 ms even on 24 MB logs).
 *  - Asynchronous trace file writes off the UI/Go thread.
 */
object ConnectTrace {

    private const val MAX_LINES = 36
    private const val MAX_FILE_BYTES = 24 * 1024
    private const val TRACE_FILE_NAME = "connect_trace.txt"
    private const val LOG_TAIL_LINES = 10
    private const val TAIL_SCAN_BYTES = 96 * 1024L
    private const val TAIL_SCAN_LINES = 450

    private val ERROR_OR_FATAL_REGEX = Regex("level=(ERROR|FATAL)", RegexOption.IGNORE_CASE)
    private val WARN_REGEX = Regex("level=WARN", RegexOption.IGNORE_CASE)
    private val NOISE_REGEX = Regex(
        "Connection owner not found|searchProcessInfo|inbound connection from 127\\.0\\.0\\.1|inbound/mixed\\[bypass-in\\]|inbound DNS packet|exchanged A\\s+|user_messages|race_transport\\.go|got DNS:|offline URL test",
        RegexOption.IGNORE_CASE,
    )
    private val TRAFFIC_REGEX = Regex(
        "samizdat|shadowsocks|vless|vmess|trojan|hysteria|twiddle|proxyless|url.?test|auto.?select|outbound/(?!direct)|tun-in|handshake|dial|timeout|reset|eof|refused|unreachable|no route|self-capture|wireguard|proton|ad_block|aimobix_adblock",
        RegexOption.IGNORE_CASE,
    )

    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES + 4)
    private val attemptStartMs = AtomicLong(0L)
    private val traceWriter = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aimobix-trace-io").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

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
        AppLog.attachStorage(filesDir, dataDir)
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
        AppLog.info(LogCategory.VPN, label)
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
        val lower = step.lowercase()
        val level = when {
            lower.contains("error") || lower.contains("failed") || lower.contains("timeout") -> LogLevel.ERROR
            lower.contains("warn") || lower.contains("retry") || lower.contains("fallback") || lower.contains("stall") -> LogLevel.WARN
            else -> LogLevel.INFO
        }
        val cat = when {
            lower.contains("proton") || lower.contains("wireguard") -> LogCategory.PROTON
            lower.contains("game") || lower.contains("gaming") -> LogCategory.GAME
            lower.contains("mtu") -> LogCategory.MTU
            lower.contains("dns") -> LogCategory.DNS
            lower.contains("server") || lower.contains("url test") -> LogCategory.SERVER
            lower.contains("netmonitor") || lower.contains("netrecovery") || lower.contains("link") -> LogCategory.NET
            lower.contains("call") || lower.contains("suspended") -> LogCategory.CALL
            lower.contains("adblock") || lower.contains("block ads") || lower.contains("ad_block") -> LogCategory.ADBLOCK
            else -> LogCategory.VPN
        }
        AppLog.append(level, cat, step)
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
            traceWriter.execute { runCatching { if (f.exists()) f.delete() } }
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
                sb.appendLine("--- .lantern/logs (tail) ---")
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
            AppLog.readTailLines(newest, maxBytes = TAIL_SCAN_BYTES, maxLines = maxLines)
                .joinToString("\n") { it.take(240) }
        }.getOrDefault("")
    }

    /** O(1) tail-seek scanner — reads at most 96 KB so 24+ MB `lantern.log` never hangs the UI. */
    fun readLanternErrorHighlights(maxLines: Int = 22): String {
        val dir = lanternLogDir ?: return ""
        return runCatching {
            if (!dir.exists() || !dir.isDirectory) return@runCatching ""
            val newest = dir.listFiles()
                ?.filter { it.isFile && it.length() > 0L }
                ?.maxByOrNull { it.lastModified() }
                ?: return@runCatching ""

            val scanWindow = AppLog.readTailLines(
                file = newest,
                maxBytes = TAIL_SCAN_BYTES,
                maxLines = TAIL_SCAN_LINES,
            )
            val errCount = scanWindow.count { ERROR_OR_FATAL_REGEX.containsMatchIn(it) }
            val warnCount = scanWindow.count { WARN_REGEX.containsMatchIn(it) }

            val errors = groupLines(
                scanWindow.filter {
                    ERROR_OR_FATAL_REGEX.containsMatchIn(it) &&
                        !it.contains("user_messages", ignoreCase = true)
                },
                limit = (maxLines / 2).coerceIn(5, 10),
            )
            val warns = groupLines(
                scanWindow.filter {
                    WARN_REGEX.containsMatchIn(it) &&
                        !it.contains("user_messages", ignoreCase = true)
                },
                limit = 5,
            )
            val traffic = scanWindow.filter { line ->
                !ERROR_OR_FATAL_REGEX.containsMatchIn(line) &&
                    !WARN_REGEX.containsMatchIn(line) &&
                    !NOISE_REGEX.containsMatchIn(line) &&
                    TRAFFIC_REGEX.containsMatchIn(line)
            }.takeLast(6)

            val kb = newest.length() / 1024L
            buildList {
                add("[${newest.name} ${kb}KB tail=${scanWindow.size} err=$errCount warn=$warnCount]")
                if (errors.isNotEmpty()) {
                    add("-- ERRORS --")
                    addAll(errors)
                }
                if (warns.isNotEmpty()) {
                    add("-- WARNS --")
                    addAll(warns)
                }
                if (traffic.isNotEmpty()) {
                    add("-- TRAFFIC --")
                    addAll(traffic.map { shortenLogLine(it) })
                }
                if (errors.isEmpty() && warns.isEmpty() && traffic.isEmpty()) {
                    addAll(
                        scanWindow
                            .filterNot { NOISE_REGEX.containsMatchIn(it) }
                            .takeLast(8)
                            .map { shortenLogLine(it) }
                    )
                }
            }.joinToString("\n")
        }.getOrDefault("")
    }

    private fun groupLines(lines: List<String>, limit: Int): List<String> {
        if (lines.isEmpty()) return emptyList()
        val counts = LinkedHashMap<String, Int>()
        val samples = LinkedHashMap<String, String>()
        for (line in lines) {
            val key = line
                .replace(Regex("time=\"[^\"]+\""), "")
                .replace(Regex("id=\\d+"), "id=N")
                .replace(Regex("transport=\\d+"), "transport=N")
                .replace(Regex("duration=\\S+"), "")
                .replace(Regex("took=\\S+"), "")
                .replace(
                    Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", RegexOption.IGNORE_CASE),
                    "UUID",
                )
                .replace(Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d+)?\\b"), "[ip]")
                .trim()
                .take(160)
            counts[key] = (counts[key] ?: 0) + 1
            samples[key] = shortenLogLine(line)
        }
        return counts.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { (k, n) -> if (n > 1) "(x$n) ${samples[k]}" else samples[k].orEmpty() }
    }

    private fun shortenLogLine(line: String): String = line
        .replace(Regex("^time=\"[^\"]+\"\\s*"), "")
        .replace(Regex("\\s+pkg=\\S+\\s+source\\.func=\\S+\\s+source\\.file=\\S+"), "")
        .trim()
        .take(260)

    private fun appendLocked(step: String, nowMs: Long) {
        val clean = step.replace('\n', ' ').trim().take(240)
        if (clean.isEmpty()) return
        val elapsed = (nowMs - attemptStartMs.get()).coerceAtLeast(0L)
        val entry = "+${elapsed}ms $clean"
        if (lines.size >= MAX_LINES) {
            lines.removeFirst()
        }
        lines.addLast(entry)
        val snapshot = lines.toList()
        _entries.value = snapshot
        _lastStep.value = clean
        val f = traceFile ?: return
        traceWriter.execute {
            runCatching {
                val content = snapshot.joinToString("\n")
                val trimmed = if (content.length > MAX_FILE_BYTES) content.takeLast(MAX_FILE_BYTES) else content
                f.writeText(trimmed, Charsets.UTF_8)
            }
        }
    }
}
