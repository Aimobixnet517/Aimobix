package io.aimobix.vpn.service

import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.LogEntry
import io.aimobix.vpn.model.LogLevel
import io.aimobix.vpn.security.SecureVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lag-free, zero-permission local logger backing Settings -> Log.
 *  - Off-main-thread single-thread writer (ZERO blocking disk I/O on UI or Go threads).
 *  - Coalesced StateFlow emissions (max ~6 updates/sec) so connect bursts never stall Compose.
 *  - Tail-seeking readers (`RandomAccessFile`) handle multi-MB `lantern.log` files in <2 ms.
 *  - Auto-prunes bloated `lantern.log` (> 3 MB) so disk & startup never bog down.
 */
object AppLog {

    private const val MAX_ENTRIES = 380
    private const val MAX_FILE_BYTES = 128 * 1024L
    private const val MAX_LANTERN_LOG_BYTES = 3 * 1024 * 1024L
    private const val PRUNED_LANTERN_KEEP_BYTES = 192 * 1024L
    private const val TAIL_READ_BYTES = 80 * 1024L
    private const val LOG_FILE_NAME = "aimobix_log.txt"

    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(MAX_ENTRIES + 8)
    private val flushPending = AtomicBoolean(false)
    private val pendingWrites = ArrayDeque<String>(64)

    @Volatile
    private var suppressDiskFlush: Boolean = false

    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    private val ioExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "aimobix-log-io").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    @Volatile
    private var logFile: File? = null

    @Volatile
    private var lanternLogDir: File? = null

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    /** Reduce disk write churn when needed (keeps live in-memory logs). */
    fun setLowOverheadMode(enabled: Boolean) {
        suppressDiskFlush = enabled
    }

    fun attachStorage(filesDir: File, dataDir: File?) {
        val target = File(filesDir, LOG_FILE_NAME)
        logFile = target
        if (dataDir != null) {
            lanternLogDir = File(dataDir, ".lantern/logs")
        }
        synchronized(lock) {
            if (buffer.isEmpty() && target.exists() && target.length() > 0L) {
                runCatching {
                    val now = System.currentTimeMillis()
                    readTailLines(target, maxBytes = 48 * 1024L, maxLines = 100)
                        .filter { it.isNotBlank() }
                        .forEach { raw -> buffer.addLast(parsePersistedLine(raw, now)) }
                    _entries.value = buffer.toList()
                }
            }
        }
    }

    /** Caps bloated .lantern log files BEFORE Go initializes logging. */
    fun pruneOversizedLanternLogs(dataDir: File? = lanternLogDir?.parentFile?.parentFile) {
        val dir = lanternLogDir ?: dataDir?.let { File(it, ".lantern/logs") } ?: return
        runCatching {
            if (!dir.exists() || !dir.isDirectory) return@runCatching
            dir.listFiles()?.filter { it.isFile && it.length() > MAX_LANTERN_LOG_BYTES }?.forEach { file ->
                val oldSize = file.length()
                val tail = readTailBytes(file, PRUNED_LANTERN_KEEP_BYTES)
                val firstNl = tail.indexOf('\n'.code.toByte())
                val clean = if (firstNl in 0 until tail.size - 1) tail.copyOfRange(firstNl + 1, tail.size) else tail
                file.writeBytes(clean)
                info(LogCategory.CORE, "Pruned oversized ${file.name}: ${oldSize / 1024}KB -> ${file.length() / 1024}KB")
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
        val clean = message.replace('\n', ' ').replace('\r', ' ').trim().take(340)
        if (clean.isEmpty()) return
        val entry = LogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            category = category,
            message = clean,
        )
        val formatted = formatEntry(entry)
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            if (!suppressDiskFlush || level != LogLevel.INFO) {
                if (pendingWrites.size < 256) {
                    pendingWrites.addLast(formatted)
                }
            }
        }
        scheduleFlush()
    }

    private fun scheduleFlush() {
        if (!flushPending.compareAndSet(false, true)) return
        ioExecutor.schedule({
            try {
                val snapshot: List<LogEntry>
                val batch: List<String>
                synchronized(lock) {
                    flushPending.set(false)
                    snapshot = buffer.toList()
                    batch = pendingWrites.toList()
                    pendingWrites.clear()
                }
                _entries.value = snapshot
                if (batch.isNotEmpty()) {
                    persistBatch(batch)
                }
            } catch (_: Throwable) {
                flushPending.set(false)
            }
        }, 140L, TimeUnit.MILLISECONDS)
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            pendingWrites.clear()
            _entries.value = emptyList()
        }
        val f = logFile
        if (f != null) {
            ioExecutor.execute {
                runCatching { if (f.exists()) f.delete() }
            }
        }
    }

    fun formatEntry(entry: LogEntry): String {
        val ts = entry.rawTimestamp ?: timeFmt.get()?.format(Date(entry.timestampMs)).orEmpty()
        val lvl = when (entry.level) {
            LogLevel.INFO -> "I"
            LogLevel.WARN -> "W"
            LogLevel.ERROR -> "E"
        }
        return "$ts [$lvl/${entry.category.tag}] ${entry.message}"
    }

    /** Call on a background dispatcher (`Dispatchers.IO`) when including Lantern logs. */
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
        val sb = StringBuilder(4096)
        if (filtered.isEmpty()) {
            sb.append("(no log entries)")
        } else {
            filtered.forEach { sb.appendLine(formatEntry(it)) }
        }
        if (includeLanternLogs) {
            val diag = ConnectTrace.readLanternErrorHighlights(maxLines = 28)
            if (diag.isNotBlank()) {
                sb.appendLine()
                sb.appendLine("--- .lantern/logs (tail) ---")
                sb.append(diag)
            }
        }
        return sb.toString().trimEnd()
    }

    /**
     * Exports redacted logs + ConnectTrace + crash/proton error files to `filesDir/logs/aimobix_log_*.txt`
     * (`0600`, auto-purges exports older than 24h) for easy file sharing via FileProvider.
     */
    fun exportToFile(
        filesDir: File,
        filter: LogCategory? = null,
        errorsOnly: Boolean = false,
        includeLanternLogs: Boolean = true,
    ): File {
        val dir = File(filesDir, "logs").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".txt") && f.lastModified() < cutoff) f.delete()
            }
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val target = File(dir, "aimobix_log_$stamp.txt")
        val content = buildString {
            appendLine("=== Aimobix Log Export ($stamp) ===")
            appendLine("Version ${io.aimobix.vpn.BuildConfig.VERSION_NAME} (${io.aimobix.vpn.BuildConfig.VERSION_CODE})")
            appendLine()
            appendLine(formatAll(filter = filter, errorsOnly = errorsOnly, includeLanternLogs = includeLanternLogs))
            val protonErr = File(filesDir, "last_proton_error.txt")
            if (protonErr.exists() && protonErr.length() > 0L) {
                appendLine()
                appendLine("--- last_proton_error.txt ---")
                appendLine(protonErr.readText(Charsets.UTF_8).take(2000))
            }
            val crash = File(filesDir, "last_crash.txt")
            if (crash.exists() && crash.length() > 0L) {
                appendLine()
                appendLine("--- last_crash.txt ---")
                appendLine(crash.readText(Charsets.UTF_8).take(2000))
            }
        }
        target.writeText(SecureVault.redactSensitive(content), Charsets.UTF_8)
        SecureVault.restrictFilePermissions(target)
        return target
    }

    /** Fast tail-seek reader for `.lantern/logs` — O(1) even on 24+ MB files. */
    fun readLanternTail(maxLines: Int = 60): String {
        val dir = lanternLogDir ?: return ""
        return runCatching {
            if (!dir.exists() || !dir.isDirectory) return@runCatching ""
            val newest = dir.listFiles()
                ?.filter { it.isFile && it.length() > 0L }
                ?.maxByOrNull { it.lastModified() }
                ?: return@runCatching ""
            readTailLines(newest, maxBytes = TAIL_READ_BYTES, maxLines = maxLines)
                .joinToString("\n") { it.take(260) }
        }.getOrDefault("")
    }

    internal fun readTailLines(file: File, maxBytes: Long = TAIL_READ_BYTES, maxLines: Int = 120): List<String> {
        val bytes = readTailBytes(file, maxBytes)
        if (bytes.isEmpty()) return emptyList()
        val text = String(bytes, Charsets.UTF_8)
        val lines = text.lineSequence().toList()
        val clean = if (file.length() > maxBytes && lines.size > 1) lines.drop(1) else lines
        return clean.takeLast(maxLines)
    }

    internal fun readTailBytes(file: File, maxBytes: Long): ByteArray {
        if (!file.exists()) return ByteArray(0)
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len <= 0L) return ByteArray(0)
            val toRead = minOf(len, maxBytes).toInt()
            raf.seek(len - toRead)
            val buf = ByteArray(toRead)
            raf.readFully(buf)
            return buf
        }
    }

    private fun persistBatch(lines: List<String>) {
        val f = logFile ?: return
        runCatching {
            if (f.exists() && f.length() > MAX_FILE_BYTES) {
                val keep = readTailBytes(f, MAX_FILE_BYTES / 2)
                val nl = keep.indexOf('\n'.code.toByte())
                val trimmed = if (nl in 0 until keep.size - 1) keep.copyOfRange(nl + 1, keep.size) else keep
                f.writeBytes(trimmed)
            }
            val block = buildString { lines.forEach { appendLine(it) } }
            f.appendText(block, Charsets.UTF_8)
        }
    }

    private fun parsePersistedLine(raw: String, fallbackTs: Long): LogEntry {
        val lvl = when {
            raw.contains("[E/") -> LogLevel.ERROR
            raw.contains("[W/") -> LogLevel.WARN
            else -> LogLevel.INFO
        }
        val cat = LogCategory.entries.firstOrNull { raw.contains("/${it.tag}]") } ?: LogCategory.APP
        val rawTs = raw.substringBefore(" [", "").takeIf { it.length in 8..16 }
        val body = raw.substringAfter("] ", raw)
        return LogEntry(timestampMs = fallbackTs, level = lvl, category = cat, message = body, rawTimestamp = rawTs)
    }
}
