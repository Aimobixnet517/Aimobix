package io.aimobix.vpn.engine.sni

import android.content.Context
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The SNI setting. A local ByeDPI SOCKS5 proxy sends a decoy ClientHello carrying an allowed name
 * with a TTL too low to reach the server, and/or reshapes the real one. The real handshake and its
 * certificate check are unchanged. No root is needed. Methods that do their own TLS with a free
 * choice of name (Proton) use the name directly instead.
 */
object SniShield {
    data class Suggestion(val sni: String, val iranian: Boolean)

    /** Names filters are reluctant to block. Which works depends on the network: use the test. */
    val SUGGESTIONS = listOf(
        Suggestion("www.digikala.com", true), Suggestion("www.aparat.com", true), Suggestion("snapp.ir", true),
        Suggestion("www.microsoft.com", false), Suggestion("auth.vercel.com", false),
        Suggestion("www.hcaptcha.com", false),
    )

    enum class Strategy(val id: String) {
        FAKE("fake"), FAKE_NEAR("fake-near"), DISORDER("disorder"), RECORD("record"), FAKE_RECORD("fake-record");

        /**
         * With [fallback] a connection is first made untouched. If it is reset or times out, this
         * technique is tried, then every other one in turn, so turning the setting on cannot break
         * what already works and one blocked technique does not end the attempt.
         */
        fun arguments(sni: String, fallback: Boolean): List<String> {
            if (!fallback) return listOf("--proto", "tls") + technique(sni)
            return listOf("--tcp-timeout", "5") + (listOf(this) + entries.filter { it != this })
                .flatMap { listOf("--auto", "torst,ssl_err", "--proto", "tls") + it.technique(sni) }
        }

        private fun technique(sni: String): List<String> {
            val fake = listOf("--fake", "-1", "--fake-sni", sni)
            return when (this) {
                FAKE -> fake + listOf("--ttl", "8")
                FAKE_NEAR -> fake + listOf("--ttl", "4")
                DISORDER -> listOf("--disorder", "1")
                RECORD -> listOf("--tlsrec", "1+s")
                FAKE_RECORD -> fake + listOf("--ttl", "6", "--tlsrec", "1+s")
            }
        }

        companion object {
            fun of(id: String?): Strategy = entries.firstOrNull { it.id == id } ?: FAKE
        }
    }

    data class Settings(val enabled: Boolean, val sni: String, val strategy: Strategy)

    private const val PREFS = "aimobix_sni"
    private val HOST = Regex("^(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,24}$")

    fun cleanSni(value: String): String? = value.trim().lowercase().takeIf { HOST.matches(it) }

    fun load(context: Context): Settings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Settings(
            enabled = prefs.getBoolean("enabled", false), // off for now (user request, 2026-12-22)
            sni = cleanSni(prefs.getString("sni", "").orEmpty()) ?: SUGGESTIONS.first().sni,
            strategy = Strategy.of(prefs.getString("strategy", null)),
        )
    }

    fun save(context: Context, settings: Settings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", settings.enabled)
            .putString("sni", settings.sni)
            .putString("strategy", settings.strategy.id)
            .apply()
    }

    /** What the test got through with: "name" (the site itself) or "proton". */
    fun verified(context: Context, what: String, sni: String): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("verified_$what", null) == sni

    fun setVerified(context: Context, what: String, sni: String, works: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (works) prefs.edit().putString("verified_$what", sni).apply()
        else if (verified(context, what, sni)) prefs.edit().remove("verified_$what").apply()
    }

    private var process: Process? = null
    private var running: Pair<List<String>, Int>? = null

    private fun executable(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libciadpi.so")

    /** Starts one private proxy; the caller destroys it. Used by the test and by [port]. */
    fun launch(context: Context, sni: String, strategy: Strategy, fallback: Boolean): Pair<Process, Int> {
        val binary = executable(context)
        check(binary.isFile) { "The SNI component is not included in this build" }
        val port = ServerSocket(0).use { it.localPort }
        val child = ProcessBuilder(listOf(binary.absolutePath, "--ip", "127.0.0.1", "--port", "$port") + strategy.arguments(sni, fallback))
            .redirectErrorStream(true)
            .redirectOutput(File(context.cacheDir, "sni-proxy.log"))
            .start()
        repeat(40) {
            if (runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 100) } }.isSuccess) {
                return child to port
            }
            Thread.sleep(50)
        }
        child.destroy()
        error("The SNI proxy did not start")
    }

    /**
     * The local SOCKS5 port while the setting is on, otherwise null. A failure is logged and the
     * method connects without it, rather than failing altogether.
     */
    @Synchronized
    fun port(context: Context): Int? {
        val settings = load(context)
        if (!settings.enabled) {
            stop()
            return null
        }
        val wanted = settings.strategy.arguments(settings.sni, true)
        running?.let { (arguments, port) ->
            if (arguments == wanted && runCatching { process?.exitValue() }.isFailure) return port
        }
        stop()
        return runCatching { launch(context, settings.sni, settings.strategy, fallback = true) }
            .onFailure { AppLog.warn(LogCategory.NET, "SNI proxy: ${it.message}") }
            .getOrNull()
            ?.let { (child, port) ->
                process = child
                running = wanted to port
                AppLog.info(LogCategory.NET, "SNI proxy on: ${settings.strategy.id} · ${settings.sni}")
                port
            }
    }

    @Synchronized
    fun stop() {
        process?.destroy()
        process = null
        running = null
    }
}
