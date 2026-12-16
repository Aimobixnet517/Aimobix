package io.aimobix.vpn.service

import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.LogEntry
import io.aimobix.vpn.model.LogLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Unified, zero-permission local application logger backing Settings -> Log.
 * Captures everything live: app lifecycle, VPN state, network/call transitions,
 * speed/ping measurements, server updates/tests/selections, live DNS events,
 * AdBlock updates/hits, Auto MTU choices, warnings, errors, and `.lantern/logs`.
 */
object AppLog {

    private const val MAX_ENTRIES = 450
    private const val MAX_FILE_BYTES = 128 * 1024
    private const val LOG_FILE_NAME = "aimobix_log.txt"

    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(MAX_ENTRIES + 8)
    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    @Volatile
    private var logFile: File? = null

    @Volatile
    private var lanternLogDir: File? = null

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    fun attachStorage(filesDir: File, dataDir: File?) {
        logFile = File(filesDir, LOG_FILE_NAME)
        if (dataDir != null) {
            lanternLogDir = File(dataDir, ".lantern/logs")
        }
        synchronized(lock) {
            if (buffer.isEmpty()) {
                val f = logFile
                if (f != null && f.exists() && f.length() > 0L) {
                    runCatching {
                        val now = System.currentTimeMillis()
                        f.readLines(Charsets.UTF_8)
                            .takeLast(120)
                            .filter { it.isNotBlank() }
                            .forEach { raw ->
                                buffer.addLast(parsePersistedLine(raw, now))
                            }
                        _entries.value = buffer.toList()
                    }
                }
            }
        }
    }

    fun info(category: LogCategory, message: String) {
        append(LogLevel.INFO, category, message)
    }

    fun warn(category: LogCategory, message: String) {
        append(LogLevel.WARN, category, message)
    }

    fun error(category: LogCategory, message: String) {
        append(LogLevel.ERROR, category, message)
    }

    fun append(level: LogLevel, category: LogCategory, message: String) {
        val clean = message.replace('\n', ' ').replace('\r', ' ').trim().take(360)
        if (clean.isEmpty()) return
        val entry = LogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            category = category,
            message = clean,
        )
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _entries.value = buffer.toList()
            persistLocked(entry)
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
        }
        val f = logFile
        if (f != null) {
            runCatching { if (f.exists()) f.delete() }
        }
    }

    fun formatEntry(entry: LogEntry): String {
        val ts = timeFmt.get()?.format(Date(entry.timestampMs)).orEmpty()
        val lvl = when (entry.level) {
            LogLevel.INFO -> "I"
            LogLevel.WARN -> "W"
            LogLevel.ERROR -> "E"
        }
        return "$ts [$lvl/${entry.category.tag}] ${entry.message}"
    }

    fun formatAll(
        filter: LogCategory? = null,
        errorsOnly: Boolean = false,
        includeLanternLogs: Boolean = false,
    ): String {
        val snap = synchronized(lock) { buffer.toList() }
        val filtered = snap.filter { entry ->
            (filter == null || entry.category == filter) &&
                (!errorsOnly || entry.level == LogLevel.ERROR || entry.level == LogLevel.WARN)
        }
        val sb = StringBuilder()
        if (filtered.isEmpty()) {
            sb.append("(no log entries)")
        } else {
            filtered.forEach { sb.appendLine(formatEntry(it)) }
        }
        if (includeLanternLogs) {
            val diag = ConnectTrace.readLanternErrorHighlights(maxLines = 28)
            if (diag.isNotBlank()) {
                sb.appendLine()
                sb.appendLine("--- .lantern/logs ---")
                sb.append(diag)
            }
        }
        return sb.toString().trimEnd()
    }

    fun readLanternTail(maxLines: Int = 60): String {
        val dir = lanternLogDir ?: return ""
        return runCatching {
            if (!dir.exists() || !dir.isDirectory) return@runCatching ""
            val newest = dir.listFiles()
                ?.filter { it.isFile && it.length() > 0L }
                ?.maxByOrNull { it.lastModified() }
                ?: return@runCatching ""
            newest.readLines(Charsets.UTF_8)
                .takeLast(maxLines)
                .joinToString("\n") { it.take(260) }
        }.getOrDefault("")
    }

    private fun persistLocked(entry: LogEntry) {
        val f = logFile ?: return
        runCatching {
            if (f.exists() && f.length() > MAX_FILE_BYTES) {
                val keep = f.readText(Charsets.UTF_8).takeLast(MAX_FILE_BYTES / 2)
                val nl = keep.indexOf('\n')
                f.writeText(if (nl >= 0) keep.substring(nl + 1) else keep, Charsets.UTF_8)
            }
            f.appendText(formatEntry(entry) + "\n", Charsets.UTF_8)
        }
    }

    private fun parsePersistedLine(raw: String, fallbackTs: Long): LogEntry {
        val lvl = when {
            raw.contains("[E/") -> LogLevel.ERROR
            raw.contains("[W/") -> LogLevel.WARN
            else -> LogLevel.INFO
        }
        val cat = LogCategory.entries.firstOrNull { raw.contains("/${it.tag}]") } ?: LogCategory.APP
        val body = raw.substringAfter("] ", raw)
        return LogEntry(timestampMs = fallbackTs, level = lvl, category = cat, message = body)
    }
}
