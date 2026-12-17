package io.aimobix.vpn.engine.lantern

import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.ServerLocationGroup
import java.util.Locale

/**
 * Pure-Kotlin parser & location grouper for Lantern's `Mobile.getAvailableServers()` JSON.
 * Matches `getlantern/lantern` `available_servers.dart` schema cleanly:
 *  - Respects `isLantern` (defaulting to `true` only if absent on older payloads) while keeping
 *    private/other non-helper servers visible in a separate group so NOTHING is ever dropped.
 *  - Groups Lantern servers by `(countryCode, country, city)` selecting the fastest reachable
 *    representative server per location, while preserving ALL individual endpoints inside each group.
 *  - Zero Android `org.json` dependency so every rule is JVM unit-testable.
 */
object LanternServers {

    const val AUTO_TAG = VpnMethodEngine.AUTO_SERVER_TAG

    /** Converts a 2-letter ISO country code (e.g. "DE", "NL", "US") to a flag emoji. */
    fun countryFlag(countryCode: String?): String {
        val code = countryCode?.trim()?.uppercase(Locale.US).orEmpty()
        if (code.length != 2 || !code[0].isLetter() || !code[1].isLetter()) return "🌐"
        val first = Character.codePointAt(code, 0) - 'A'.code + 0x1F1E6
        val second = Character.codePointAt(code, 1) - 'A'.code + 0x1F1E6
        return String(Character.toChars(first)) + String(Character.toChars(second))
    }

    /**
     * Parses Lantern's JSON array of server objects into UI-ready [ServerConfigItem]s.
     * Excludes internal helper/selector tags matching upstream `isHelperTag` / `isPersonalProxyGroup`.
     * Sorts fastest reachable servers first, then untested/testing, then failed.
     */
    fun parseServersJson(
        rawJson: String?,
        selectedTag: String = AUTO_TAG,
        isTesting: Boolean = false,
    ): List<ServerConfigItem> {
        val trimmed = rawJson?.trim().orEmpty()
        if (trimmed.isEmpty() || !trimmed.startsWith("[")) return emptyList()

        val objects = splitTopLevelJsonObjects(trimmed)
        val effectiveSelected = selectedTag.trim().ifBlank { AUTO_TAG }
        val result = ArrayList<ServerConfigItem>(objects.size)

        for (obj in objects) {
            val tag = extractString(obj, "tag").orEmpty().trim()
            if (tag.isEmpty()) continue
            if (isInternalTag(tag)) continue

            val type = extractString(obj, "type").orEmpty().trim()
            val isLantern = extractBoolean(obj, "isLantern")
                ?: extractBoolean(obj, "is_lantern")
                ?: true
            val locationObj = extractObject(obj, "location")
            val historyObj = extractObject(obj, "selection_history")
            val outboundObj = extractObject(obj, "outbound")
            val endpointObj = extractObject(obj, "endpoint")

            val country = locationObj?.let { extractString(it, "country") }.orEmpty().trim()
            val countryCode = locationObj?.let { extractString(it, "country_code") }.orEmpty().trim().uppercase(Locale.US)
            val city = locationObj?.let { extractString(it, "city") }.orEmpty().trim()
            val serverHost = outboundObj?.let { extractString(it, "server") }
                ?.takeIf { it.isNotBlank() }
                ?: endpointObj?.let { extractString(it, "server") }.orEmpty().trim()

            val delayMs = historyObj?.let { extractInt(it, "last_success_delay_ms") } ?: 0
            val failures = historyObj?.let { extractInt(it, "consecutive_failures") } ?: 0

            result.add(
                ServerConfigItem(
                    tag = tag,
                    type = type,
                    country = country,
                    countryCode = countryCode,
                    city = city,
                    serverHost = serverHost,
                    delayMs = delayMs.coerceAtLeast(0),
                    consecutiveFailures = failures.coerceAtLeast(0),
                    isSelected = tag.equals(effectiveSelected, ignoreCase = false),
                    isAuto = false,
                    isTesting = isTesting,
                    isLantern = isLantern,
                )
            )
        }

        val deduped = result
            .groupBy { it.tag }
            .values
            .map { group ->
                group.minByOrNull { item -> serverRank(item) } ?: group.first()
            }

        return deduped.sortedWith(
            compareBy<ServerConfigItem>(
                {
                    when {
                        it.consecutiveFailures == 0 && it.delayMs > 0 -> 0
                        it.consecutiveFailures == 0 -> 1
                        else -> 2
                    }
                },
                { if (it.delayMs > 0) it.delayMs else Int.MAX_VALUE },
                { it.country.lowercase(Locale.US) },
                { it.city.lowercase(Locale.US) },
                { it.tag.lowercase(Locale.US) },
            )
        )
    }

    /**
     * Groups servers into clean Lantern Location rows (matching `available_servers.dart`
     * `lanternServerLocations`) while preserving every individual endpoint inside `servers`.
     * Lantern locations appear first, sorted by health/latency then country/city;
     * any non-Lantern/private servers follow separately so zero configs are missed.
     */
    fun groupByLocation(servers: List<ServerConfigItem>): List<ServerLocationGroup> {
        if (servers.isEmpty()) return emptyList()

        val lanternPart = servers.filter { it.isLantern }
        val otherPart = servers.filterNot { it.isLantern }

        fun buildGroups(list: List<ServerConfigItem>, isLanternGroup: Boolean): List<ServerLocationGroup> {
            return list
                .groupBy { node ->
                    val cc = node.countryCode.trim().uppercase(Locale.US)
                    val c = node.country.trim().lowercase(Locale.US)
                    val ct = node.city.trim().lowercase(Locale.US)
                    if (cc.isEmpty() && c.isEmpty() && ct.isEmpty()) "tag:${node.tag}" else "$cc|$c|$ct"
                }
                .map { (key, members) ->
                    val sortedMembers = members.sortedWith(
                        compareBy<ServerConfigItem>(
                            { serverRank(it) },
                            { it.tag.lowercase(Locale.US) },
                        )
                    )
                    val best = sortedMembers.first()
                    ServerLocationGroup(
                        key = "${if (isLanternGroup) "L" else "P"}:$key",
                        country = best.country,
                        countryCode = best.countryCode,
                        city = best.city,
                        bestServer = best,
                        servers = sortedMembers,
                        isLanternGroup = isLanternGroup,
                    )
                }
                .sortedWith(
                    compareBy<ServerLocationGroup>(
                        {
                            when {
                                it.bestServer.consecutiveFailures == 0 && it.bestServer.delayMs > 0 -> 0
                                it.bestServer.consecutiveFailures == 0 -> 1
                                else -> 2
                            }
                        },
                        { if (it.bestServer.delayMs > 0) it.bestServer.delayMs else Int.MAX_VALUE },
                        { it.country.lowercase(Locale.US) },
                        { it.city.lowercase(Locale.US) },
                    )
                )
        }

        return buildGroups(lanternPart, true) + buildGroups(otherPart, false)
    }

    /** Formats a human-readable location title from `GetAutoLocation()` JSON or plain text. */
    fun formatLocationText(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (!text.startsWith("{")) return text
        val loc = extractObject(text, "location") ?: text
        val city = extractString(loc, "city").orEmpty().trim()
        val country = extractString(loc, "country").orEmpty().trim()
        val code = extractString(loc, "country_code").orEmpty().trim()
        val flag = if (code.length == 2) "${countryFlag(code)} " else ""
        return when {
            city.isNotEmpty() && country.isNotEmpty() -> "$flag$city, $country"
            country.isNotEmpty() -> "$flag$country"
            city.isNotEmpty() -> "$flag$city"
            else -> extractString(text, "tag").orEmpty().trim()
        }
    }

    private fun serverRank(item: ServerConfigItem): Int = when {
        item.consecutiveFailures == 0 && item.delayMs > 0 -> item.delayMs
        item.consecutiveFailures == 0 -> 1_000_000
        else -> 2_000_000 + item.consecutiveFailures
    }

    private fun isInternalTag(tag: String): Boolean {
        val lower = tag.lowercase(Locale.US)
        return lower == "auto" ||
            lower == "manual" ||
            lower == "direct" ||
            lower == "block" ||
            lower == "proxyless" ||
            lower == "proxyless-hedge" ||
            lower == "personal-proxies" ||
            lower == "personal_proxies" ||
            lower.startsWith("helper-") ||
            lower.startsWith("pp-") ||
            lower.startsWith("personal-proxy:")
    }

    private fun splitTopLevelJsonObjects(arrayJson: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var start = -1
        var inString = false
        var escaped = false

        for (i in arrayJson.indices) {
            val ch = arrayJson[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            when (ch) {
                '{' -> {
                    if (depth == 0) start = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 0 && start >= 0) {
                        out.add(arrayJson.substring(start, i + 1))
                        start = -1
                    }
                }
            }
        }
        return out
    }

    private fun extractObject(json: String, key: String): String? {
        val valueStart = findKeyValueStart(json, key) ?: return null
        if (json[valueStart] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in valueStart until json.length) {
            val ch = json[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            if (ch == '{') depth++
            if (ch == '}') {
                depth--
                if (depth == 0) return json.substring(valueStart, i + 1)
            }
        }
        return null
    }

    private fun extractString(json: String, key: String): String? {
        val valueStart = findKeyValueStart(json, key) ?: return null
        if (json[valueStart] != '"') return null
        val sb = StringBuilder()
        var i = valueStart + 1
        while (i < json.length) {
            val ch = json[i]
            if (ch == '\\' && i + 1 < json.length) {
                when (val next = json[i + 1]) {
                    '"', '\\', '/' -> sb.append(next)
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> if (i + 5 < json.length) {
                        val hex = json.substring(i + 2, i + 6)
                        hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                        i += 4
                    }
                    else -> sb.append(next)
                }
                i += 2
            } else if (ch == '"') {
                return sb.toString()
            } else {
                sb.append(ch)
                i++
            }
        }
        return null
    }

    private fun extractInt(json: String, key: String): Int? {
        val valueStart = findKeyValueStart(json, key) ?: return null
        var end = valueStart
        while (end < json.length && (json[end].isDigit() || json[end] == '-')) {
            end++
        }
        if (end == valueStart) return null
        return json.substring(valueStart, end).toIntOrNull()
    }

    private fun extractBoolean(json: String, key: String): Boolean? {
        val valueStart = findKeyValueStart(json, key) ?: return null
        return when {
            json.startsWith("true", startIndex = valueStart) -> true
            json.startsWith("false", startIndex = valueStart) -> false
            else -> null
        }
    }

    /** Finds the first non-whitespace char after `"key":` at top level of a JSON object. */
    private fun findKeyValueStart(json: String, key: String): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        var strStart = -1
        var i = 0
        while (i < json.length) {
            val ch = json[i]
            if (escaped) {
                escaped = false
                i++
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                i++
                continue
            }
            if (ch == '"') {
                if (!inString) {
                    inString = true
                    strStart = i + 1
                } else {
                    inString = false
                    if (depth == 1 && json.substring(strStart, i) == key) {
                        var j = i + 1
                        while (j < json.length && json[j].isWhitespace()) j++
                        if (j < json.length && json[j] == ':') {
                            j++
                            while (j < json.length && json[j].isWhitespace()) j++
                            return if (j < json.length) j else null
                        }
                    }
                }
                i++
                continue
            }
            if (!inString) {
                if (ch == '{' || ch == '[') depth++
                else if (ch == '}' || ch == ']') depth--
            }
            i++
        }
        return null
    }
}
