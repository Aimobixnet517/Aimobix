package io.aimobix.vpn.mozilla

import android.content.Context
import android.net.VpnService
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.MozillaSettings
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor

/**
 * Preview build of the Mozilla method — compiled only when CI has not produced
 * app/libs/core.aar. The descriptor stays in the catalog (so the method is
 * visible) but reports isAvailable = false and every engine entry fails fast
 * instead of pretending to connect.
 */
class MozillaEngine : VpnMethodEngine {
    override val descriptor = VpnMethodDescriptor(
        id = ID,
        nameFa = "موزیلا",
        nameEn = "Mozilla VPN",
        engineTag = "MASQUE",
        supportsConfigs = true,
        supportsMethodSettings = true,
        supportsAuthWebView = false,
        isAvailable = false,
        isComingSoon = false,
    )

    override val capabilities = MethodCapabilities(
        supportsCustomAdBlockList = false,
        supportsEncryptedDns = false,
        supportsIpv6Dns = false,
        supportsSplitTunnel = true,
        supportsAutoMtu = true,
        hasBuiltInAdFilter = false,
        isVpnTunnel = true,
        supportsCustomIpDns = false,
    )

    override val isCoreBundled: Boolean = false

    private fun unavailable(): Nothing =
        throw IllegalStateException("Mozilla core (core.aar) is not bundled in this build")

    override suspend fun warmUp(context: Context) = Unit

    override suspend fun refreshConfig() = Unit

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
    ): Unit = startWithRelay(vpnService, createBuilder, policy, null)

    internal suspend fun startWithRelay(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
        relay: io.aimobix.vpn.engine.googlescript.GoogleScriptProxy?,
    ): Unit = unavailable()

    override suspend fun stop() = Unit

    override suspend fun refreshServerConfigs(
        fetchRemote: Boolean,
        protocolFilter: String,
    ): List<ServerConfigItem> = emptyList()

    override suspend fun testServerConfigs(protocolFilter: String) = Unit

    override suspend fun testSingleServerConfig(tag: String) = Unit

    override suspend fun selectServerConfig(tag: String, protocolFilter: String?) = Unit

    override fun selectedServerTag(): String = "fastest"

    override fun isRunning(): Boolean = false

    override fun currentLocation(): String = ""

    // The settings sheet compiles against the same API surface as the bundled
    // build; without core.aar every entry reports the build as unavailable.
    data class SignInState(
        val id: String,
        val step: String,
        val message: String,
        val error: String,
        val errorCode: String,
        val passwordAccepted: Boolean,
        val captcha: String,
        val accountId: String,
    ) {
        val isDone: Boolean get() = step == "done"
        val isFailed: Boolean get() = step == "failed" || step == "cancelled"
        val needsAnswer: Boolean get() = false
        val isRunning: Boolean get() = false
    }

    data class AccountRow(
        val id: String,
        val email: String,
        val status: String,
        val active: Boolean,
        val enabled: Boolean,
        val usedPercent: Double,
        val usageKnown: Boolean = false,
        val unlimited: Boolean = false,
    )

    suspend fun applySettingsNow(context: Context, settings: MozillaSettings) = Unit

    suspend fun readNetworkSettings(context: Context): Result<MozillaSettings> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun signInStart(context: Context, email: String, password: String): Result<SignInState> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun startBrowserSignIn(
        context: Context,
        email: String,
        sessionToken: String,
    ): Result<SignInState> = Result.failure(IllegalStateException("core not bundled"))

    suspend fun openSignInProxy(context: Context): Result<String> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun closeSignInProxy(context: Context): Result<Boolean> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun signInPoll(context: Context, id: String): Result<SignInState> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun signInAnswer(context: Context, id: String, value: String): Result<SignInState> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun signInCancel(context: Context, id: String): Result<Boolean> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun readExitIp(context: Context): Result<IpInfo> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun listAccounts(context: Context): Result<List<AccountRow>> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun activateAccount(context: Context, id: String): Result<Boolean> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun removeAccount(context: Context, id: String): Result<Boolean> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun engineState(context: Context): Result<Pair<String, String>> =
        Result.failure(IllegalStateException("core not bundled"))

    suspend fun hasUsableAccount(context: Context): Boolean = false

    companion object {
        const val ID = "mozilla"
    }
}
