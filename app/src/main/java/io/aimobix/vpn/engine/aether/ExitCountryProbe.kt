package io.aimobix.vpn.engine.aether

import android.content.Context
import io.aimobix.vpn.model.AetherSettings
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Availability probe for ONE exit country on the user's current network and settings:
 * spawns the engine on scratch ports (never the live connection's 1819/1820/1821),
 * watches its own words, kills it. The engine's refusal ("exit country XX unavailable")
 * is a fast, honest answer — the same words a real connect would hit.
 */
object ExitCountryProbe {

    enum class Outcome { AVAILABLE, UNAVAILABLE, FAILED }

    data class Result(val outcome: Outcome, val ms: Long, val detail: String)

    suspend fun probe(
        context: Context,
        settings: AetherSettings,
        code: String,
        mainPort: Int,
        chainPort: Int,
    ): Result = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val bin = File(context.applicationInfo.nativeLibraryDir, "libaether.so")
        if (!bin.exists()) return@withContext Result(Outcome.FAILED, 0, "engine missing")
        runCatching { bin.setExecutable(true) }

        // One fast rung of the user's own ladder, their scan/flags/exit mode — only
        // the country (and the scratch ports) differ from a real connect.
        val protocol = AetherArgs.ladder(settings).firstOrNull() ?: listOf("--masque")
        val chained = settings.exitMode != "warp"
        val args = AetherArgs.build(
            settings.copy(exitLoc = code),
            protocol,
            dns = emptyList(),
            scanOverride = "turbo",
            bindPort = mainPort,
            chainPort = if (chained) chainPort else null,
        )
        val expectedPort = if (chained) chainPort else mainPort
        val budget = when (settings.exitMode) {
            "psiphon" -> 15_000L
            "tor" -> 25_000L
            else -> 8_000L
        }
        val workDir = File(context.filesDir, "aether").apply { mkdirs() }
        val proc = ProcessBuilder(listOf(bin.absolutePath) + args)
            .directory(workDir)
            .redirectErrorStream(true)
            .apply {
                environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
                environment()["HOME"] = workDir.absolutePath
                environment()["TMPDIR"] = workDir.absolutePath
            }
            .start()
        val lines = ConcurrentLinkedQueue<String>()
        Thread({
            try {
                proc.inputStream.bufferedReader().useLines { it.forEach { l -> lines.add(l.take(300)) } }
            } catch (_: Exception) {
            }
        }, "country-probe-log").apply { isDaemon = true }.start()

        try {
            var outcome: Outcome? = null
            var detail = ""
            var sawUnavailable = false
            val deadline = started + budget
            while (outcome == null && System.currentTimeMillis() < deadline) {
                var line: String?
                while (lines.poll().also { line = it } != null) {
                    val l = line ?: continue
                    if (l.contains("unavailable")) {
                        sawUnavailable = true
                        detail = l.trim()
                    }
                    if (l.contains("listening on") && l.contains("socks")) {
                        val p = l.substringAfterLast(':').trim().toIntOrNull()
                        if (p == expectedPort) {
                            outcome = Outcome.AVAILABLE
                            detail = ""
                            break
                        }
                    }
                    if (l.trimStart().startsWith("Error") || l.contains("panicked")) {
                        detail = l.trim().take(160)
                    }
                }
                if (outcome == null && sawUnavailable) {
                    outcome = Outcome.UNAVAILABLE
                    break
                }
                if (outcome == null && !proc.isAlive) break
                if (outcome == null) kotlinx.coroutines.delay(150)
            }
            val final = outcome
                ?: if (sawUnavailable) Outcome.UNAVAILABLE else Outcome.FAILED
            val why = when (final) {
                Outcome.AVAILABLE -> ""
                Outcome.UNAVAILABLE -> detail.ifBlank { "exit $code unavailable" }
                Outcome.FAILED -> detail.ifBlank {
                    if (proc.isAlive) "timeout" else "engine exited (${runCatching { proc.exitValue() }.getOrDefault(-1)})"
                }
            }
            Result(final, System.currentTimeMillis() - started, why)
        } finally {
            runCatching {
                proc.destroy()
                if (!proc.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) proc.destroyForcibly()
            }
        }
    }
}
