package io.aimobix.vpn.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * "Every way there is": pressing Connect walks EVERY method on the user's own network
 * with their own settings — the Aether engine's full protocol ladder across each exit
 * transport (the user's own transport first), then Tor (its transport ladder),
 * Lantern, Mozilla and Proton — and keeps the first tunnel that really serves.
 * The winner is remembered per network, so the next connect tries it first.
 */
class AutoEngine : VpnMethodEngine {

    override val descriptor = VpnMethodDescriptor(
        id = ID,
        nameFa = "خودکار",
        nameEn = "Auto",
        engineTag = "ALL",
        supportsConfigs = false,
        supportsMethodSettings = true,
        supportsAuthWebView = false,
        isAvailable = true,
        isComingSoon = false,
    )

    override val capabilities: MethodCapabilities = MethodCapabilities(
        supportsCustomAdBlockList = false,
        supportsEncryptedDns = false,
        supportsIpv6Dns = true,
        supportsSplitTunnel = true,
        supportsAutoMtu = false,
        hasBuiltInAdFilter = false,
        isVpnTunnel = true,
        supportsCustomIpDns = true,
    )

    override val isCoreBundled: Boolean = true

    @Volatile private var active: VpnMethodEngine? = null
    /** The candidate whose start() is in flight, so stop() can abort it too. */
    @Volatile private var starting: VpnMethodEngine? = null
    @Volatile private var cancelled = false
    private var lastPolicy: GlobalVpnPolicy? = null

    private data class Candidate(val key: String, val label: String, val methodId: String, val exitMode: String?)

    /** User's transport first, then the other two — every way Aether can go. */
    private fun candidates(policy: GlobalVpnPolicy): List<Candidate> {
        val userMode = policy.aetherSettings.exitMode.trim().ifBlank { "warp" }
        val modes = listOf(userMode) + listOf("warp", "tor", "psiphon").filter { it != userMode }
        return modes.map { m ->
            val tag = when (m) {
                "warp" -> "Aether·WARP"
                "tor" -> "Aether+Tor"
                else -> "Aether+Psiphon"
            }
            Candidate("aether:$m", tag, "aether", m)
        } + listOf(
            Candidate("tor", "Tor", "tor", null),
            Candidate("lantern", "Lantern", "lantern", null),
            Candidate("mozilla", "Mozilla", "mozilla", null),
            Candidate("proton", "Proton", "proton", null),
        )
    }

    private fun operatorKey(context: Context): String = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val cellular = cm?.activeNetwork?.let {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        } == true
        val mcc = runCatching {
            context.getSystemService(TelephonyManager::class.java)?.networkOperator?.take(3)
        }.getOrNull().orEmpty()
        (if (cellular) "cell:${mcc.ifBlank { "?" }}" else "wifi") + if (cellular && mcc == "432") ":ir" else ""
    }.getOrDefault("wifi")

    private fun rememberWinner(context: Context, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(operatorKey(context), key).apply()
    }

    /** The winner of THIS kind of network moves to the front; the rest keep their order. */
    private fun ordered(context: Context, policy: GlobalVpnPolicy): List<Candidate> {
        val base = candidates(policy)
        val remembered = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(operatorKey(context), null)
            ?: return base
        return base.sortedByDescending { it.key == remembered }
    }

    override suspend fun warmUp(context: Context) {
        runCatching { MethodRegistry.engineFor("aether").warmUp(context) }
        runCatching { MethodRegistry.engineFor("tor").warmUp(context) }
    }

    override suspend fun refreshConfig() {
        runCatching { active?.refreshConfig() }
    }

    override suspend fun start(
        vpnService: android.net.VpnService,
        createBuilder: () -> android.net.VpnService.Builder,
        policy: GlobalVpnPolicy,
    ) = withContext(Dispatchers.IO) {
        val context = vpnService.applicationContext
        lastPolicy = policy
        cancelled = false
        active = null
        val walk = ordered(context, policy)
        var lastError = "no method ran"
        walk.forEachIndexed { index, cand ->
            if (cancelled) throw IllegalStateException("Auto: cancelled before ${cand.key}")
            val engine = MethodRegistry.engineFor(cand.methodId)
            if (engine === this@AutoEngine) return@forEachIndexed
            val effective = if (cand.exitMode != null) {
                policy.copy(aetherSettings = policy.aetherSettings.copy(exitMode = cand.exitMode))
            } else {
                policy
            }
            VpnStateBus.updateDetail("Auto · trying ${cand.label} (${index + 1}/${walk.size})…")
            ConnectTrace.record("Auto candidate ${index + 1}/${walk.size}: ${cand.key}")
            starting = engine
            try {
                engine.start(vpnService, createBuilder, effective)
                if (engine.isRunning()) {
                    active = engine
                    rememberWinner(context, cand.key)
                    VpnStateBus.updateDetail("Auto · ${cand.label} connected")
                    ConnectTrace.record("Auto winner: ${cand.key}")
                    starting = null
                    return@withContext
                }
                lastError = "${cand.label}: started but not running"
            } catch (t: Throwable) {
                lastError = "${cand.label}: ${t.message ?: t.javaClass.simpleName}"
                ConnectTrace.record("Auto candidate failed — $lastError")
                AppLog.warn(LogCategory.VPN, "Auto candidate ${cand.key} failed: ${t.message}")
                runCatching { engine.stop() }
                if (cancelled) throw IllegalStateException("Auto: cancelled during ${cand.key}")
            } finally {
                starting = null
            }
        }
        throw IllegalStateException("Auto: every method failed — $lastError")
    }

    override suspend fun stop() {
        cancelled = true
        runCatching { starting?.stop() }
        runCatching { active?.stop() }
        starting = null
        active = null
        ConnectTrace.record("Auto stopped")
        Unit
    }

    override suspend fun applyPolicy(policy: GlobalVpnPolicy, restartIfNeeded: Boolean) {
        lastPolicy = policy
        runCatching { active?.applyPolicy(policy, restartIfNeeded) }
    }

    override fun onPhysicalNetworkChanged(online: Boolean) {
        active?.onPhysicalNetworkChanged(online)
    }

    override fun isRunning(): Boolean = active?.isRunning() == true

    override fun currentLocation(): String = active?.currentLocation().orEmpty()

    /** Exit-IP lookup through whichever engine won (the app sits outside its own TUN). */
    suspend fun readExitIp(context: Context? = null): Result<io.aimobix.vpn.model.IpInfo>? =
        when (val a = active) {
            is io.aimobix.vpn.engine.aether.AetherEngine -> a.readExitIp()
            is io.aimobix.vpn.engine.tor.TorEngine -> a.readExitIp()
            is io.aimobix.vpn.mozilla.MozillaEngine -> context?.let { a.readExitIp(it) }
            else -> null
        }

    companion object {
        const val ID = "auto"
        /** Per-network memory: the candidate key that connected on this kind of network. */
        private const val PREFS = "auto_method"
    }
}
