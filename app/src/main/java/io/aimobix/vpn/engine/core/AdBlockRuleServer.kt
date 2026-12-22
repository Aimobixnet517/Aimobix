package io.aimobix.vpn.engine.core

import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tiny localhost-only (`127.0.0.1`) HTTP rule-set server + `.lantern/config.json` injector.
 *
 * WHY THIS MATTERS:
 *  In `getlantern/radiance/vpn/dnsoptions.go`, Lantern routes all TUN DNS straight into
 *  sing-box's internal `dns_fakeip` (`198.18.0.0/15`), bypassing `AimobixLocalResolver`.
 *  Radiance's `config.json` accepts `"ad_block": [{"tag","url","format":"source","download_detour":"direct"}]`
 *  (see `getlantern/common/types.go` + `singbox_rules.go`).
 *
 *  By serving Aimobix's deduplicated sing-box v3 `adblock-ruleset.json` over loopback
 *  `http://127.0.0.1:<port>/adblock.json` and injecting that rule into `config.json`,
 *  sing-box ITSELF executes `action: "reject"` on every blocked ad/tracker/spam domain
 *  at the core TUN level — zero internet fetch, zero Iran censorship, 100% real blocking.
 */
object AdBlockRuleServer {

    const val RULE_TAG = "aimobix_adblock"
    private const val PREFERRED_PORT = 41957
    private const val PATH = "/adblock.json"

    private val running = AtomicBoolean(false)
    private val acceptPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aimobix-adblock-srv").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = 0

    @Volatile
    private var rulesetProvider: () -> ByteArray = { EMPTY_RULESET }

    private val EMPTY_RULESET = """{"version":3,"rules":[{"domain_suffix":[]}]}""".toByteArray(Charsets.UTF_8)

    @Synchronized
    fun start(provider: () -> ByteArray): Int {
        rulesetProvider = provider
        if (running.get() && boundPort > 0) return boundPort

        val loopback = InetAddress.getByName("127.0.0.1")
        val socket = runCatching {
            ServerSocket(PREFERRED_PORT, 16, loopback)
        }.getOrElse {
            ServerSocket(0, 16, loopback)
        }
        serverSocket = socket
        boundPort = socket.localPort
        running.set(true)
        AppLog.info(LogCategory.ADBLOCK, "Local sing-box rule server listening on 127.0.0.1:$boundPort$PATH")

        acceptPool.execute {
            // A stop followed immediately by start can set running=true before
            // this old accept loop wakes up. Never spin on its closed socket.
            while (running.get() && serverSocket === socket && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Throwable) {
                    if (!running.get() || serverSocket !== socket || socket.isClosed) break
                    continue
                }
                Thread {
                    handleClient(client)
                }.apply { isDaemon = true }.start()
            }
        }
        return boundPort
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = 0
    }

    fun rulesetUrl(): String = if (boundPort > 0) "http://127.0.0.1:$boundPort$PATH" else ""

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 4_000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
                val reqLine = reader.readLine().orEmpty()
                // Drain headers
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isEmpty()) break
                }
                val isHead = reqLine.startsWith("HEAD ", ignoreCase = true)
                val body = rulesetProvider()
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(Charsets.US_ASCII)
                val out = s.getOutputStream()
                out.write(header)
                if (!isHead) out.write(body)
                out.flush()
            }
        }
    }

    /**
     * Pure-Kotlin JSON transformer (works identically on Android AND JVM unit tests with zero
     * `org.json` stub issues): idempotently adds or removes Aimobix's `aimobix_adblock` entry
     * inside top-level `"ad_block"` of Lantern's `config.json` without disturbing other keys.
     */
    fun patchConfigJson(rawJson: String, enabled: Boolean, ruleUrl: String): String? {
        val trimmed = rawJson.trim()
        if (trimmed.length < 2 || !trimmed.startsWith('{') || !trimmed.endsWith('}')) return null
        val oursJson = """{"tag":"$RULE_TAG","url":"$ruleUrl","format":"source","download_detour":"direct"}"""

        val adBlockRange = findTopLevelKeyRange(trimmed, "ad_block")
        if (enabled && ruleUrl.isNotBlank()) {
            if (adBlockRange != null) {
                val existingVal = trimmed.substring(adBlockRange.first, adBlockRange.last + 1).trim()
                if (existingVal.startsWith('[') && existingVal.endsWith(']')) {
                    val elements = splitTopLevelArray(existingVal)
                    val filtered = elements.filterNot { it.contains("\"$RULE_TAG\"") }
                    val alreadyExact = elements.size == filtered.size + 1 &&
                        elements.any { it.contains("\"$RULE_TAG\"") && it.contains("\"$ruleUrl\"") && it.contains("\"source\"") }
                    if (alreadyExact) return null
                    val nextArray = (filtered + oursJson).joinToString(prefix = "[", postfix = "]", separator = ",")
                    return trimmed.substring(0, adBlockRange.first) + nextArray + trimmed.substring(adBlockRange.last + 1)
                }
                return trimmed.substring(0, adBlockRange.first) + "[$oursJson]" + trimmed.substring(adBlockRange.last + 1)
            } else {
                val insertPos = trimmed.lastIndexOf('}')
                val inner = trimmed.substring(1, insertPos).trim()
                val sep = if (inner.isEmpty()) "" else ","
                return trimmed.substring(0, insertPos) + "$sep\"ad_block\":[$oursJson]}"
            }
        } else {
            if (adBlockRange == null) return null
            val existingVal = trimmed.substring(adBlockRange.first, adBlockRange.last + 1).trim()
            if (!existingVal.contains("\"$RULE_TAG\"")) return null
            if (existingVal.startsWith('[') && existingVal.endsWith(']')) {
                val filtered = splitTopLevelArray(existingVal).filterNot { it.contains("\"$RULE_TAG\"") }
                val nextArray = filtered.joinToString(prefix = "[", postfix = "]", separator = ",")
                return trimmed.substring(0, adBlockRange.first) + nextArray + trimmed.substring(adBlockRange.last + 1)
            }
            return trimmed.substring(0, adBlockRange.first) + "[]" + trimmed.substring(adBlockRange.last + 1)
        }
    }

    private fun findTopLevelKeyRange(json: String, targetKey: String): IntRange? {
        var i = 1
        val end = json.length - 1
        while (i < end) {
            i = skipWs(json, i)
            if (i >= end) return null
            if (json[i] == ',') { i++; continue }
            if (json[i] != '"') return null
            val (key, afterKey) = readJsonString(json, i) ?: return null
            var p = skipWs(json, afterKey)
            if (p >= end || json[p] != ':') return null
            p = skipWs(json, p + 1)
            val valEnd = findValueEnd(json, p) ?: return null
            if (key == targetKey) return p..valEnd
            i = valEnd + 1
        }
        return null
    }

    private fun splitTopLevelArray(arr: String): List<String> {
        val out = mutableListOf<String>()
        var i = 1
        val end = arr.length - 1
        while (i < end) {
            i = skipWs(arr, i)
            if (i >= end) break
            if (arr[i] == ',') { i++; continue }
            val elemEnd = findValueEnd(arr, i) ?: break
            out.add(arr.substring(i, elemEnd + 1).trim())
            i = elemEnd + 1
        }
        return out
    }

    private fun skipWs(s: String, start: Int): Int {
        var i = start
        while (i < s.length && s[i].isWhitespace()) i++
        return i
    }

    private fun readJsonString(s: String, start: Int): Pair<String, Int>? {
        if (start >= s.length || s[start] != '"') return null
        val sb = StringBuilder()
        var i = start + 1
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                sb.append(s[i + 1])
                i += 2
            } else if (c == '"') {
                return sb.toString() to (i + 1)
            } else {
                sb.append(c)
                i++
            }
        }
        return null
    }

    private fun findValueEnd(s: String, start: Int): Int? {
        if (start >= s.length) return null
        return when (s[start]) {
            '"' -> {
                var i = start + 1
                while (i < s.length) {
                    if (s[i] == '\\') i += 2
                    else if (s[i] == '"') return i
                    else i++
                }
                null
            }
            '{', '[' -> {
                val open = s[start]
                val close = if (open == '{') '}' else ']'
                var depth = 0
                var inStr = false
                var i = start
                while (i < s.length) {
                    val c = s[i]
                    if (inStr) {
                        if (c == '\\') i++
                        else if (c == '"') inStr = false
                    } else {
                        when (c) {
                            '"' -> inStr = true
                            open -> depth++
                            close -> {
                                depth--
                                if (depth == 0) return i
                            }
                        }
                    }
                    i++
                }
                null
            }
            else -> {
                var i = start
                while (i < s.length && s[i] != ',' && s[i] != '}' && s[i] != ']') i++
                (i - 1).coerceAtLeast(start)
            }
        }
    }

    /** Atomically updates `.lantern/config.json` on disk; returns true if the file changed. */
    fun injectIntoLanternConfig(configFile: File, enabled: Boolean): Boolean {
        if (!configFile.exists() || configFile.length() < 16L) return false
        val url = if (enabled) rulesetUrl() else ""
        if (enabled && url.isBlank()) return false
        return runCatching {
            val original = configFile.readText(Charsets.UTF_8)
            val patched = patchConfigJson(original, enabled, url) ?: return@runCatching false
            val tmp = File(configFile.parentFile, "${configFile.name}.tmp")
            tmp.writeText(patched, Charsets.UTF_8)
            if (!tmp.renameTo(configFile)) {
                configFile.writeText(patched, Charsets.UTF_8)
                tmp.delete()
            }
            AppLog.info(LogCategory.ADBLOCK, "Injected ad_block into config.json (enabled=$enabled url=$url)")
            true
        }.getOrDefault(false)
    }
}
