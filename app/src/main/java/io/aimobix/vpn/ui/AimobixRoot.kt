package io.aimobix.vpn.ui

import android.content.Intent
import android.widget.Toast
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.content.FileProvider
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.data.EngineUpdateRepository
import io.aimobix.vpn.data.PreferencesStore
import io.aimobix.vpn.data.PublicIpService
import io.aimobix.vpn.engine.core.GlobalDnsResolver
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.googlescript.GoogleScriptEngine
import io.aimobix.vpn.engine.lantern.LanternServers
import io.aimobix.vpn.engine.proton.ProtonApiClient
import io.aimobix.vpn.engine.proton.ProtonConfigBuilder
import io.aimobix.vpn.engine.proton.ProtonEngine
import io.aimobix.vpn.engine.proton.ProtonProtocol
import io.aimobix.vpn.engine.proton.ProtonReachabilityChecker
import io.aimobix.vpn.engine.proton.ProtonStore
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.AppScreen
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.mozilla.MozillaEngine
import io.aimobix.vpn.service.AimobixVpnService
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import android.app.Activity
import io.aimobix.vpn.ui.components.CustomThemePickerOverlay
import io.aimobix.vpn.ui.components.ProtonAccountOverlay
import io.aimobix.vpn.ui.theme.AimobixThemePalette
import io.aimobix.vpn.ui.theme.AimobixThemePalettes
import io.aimobix.vpn.ui.theme.AppIconSwitcher
import kotlin.system.exitProcess
import io.aimobix.vpn.service.LiveTelemetryTracker
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.components.AmbientGlassBackdrop
import io.aimobix.vpn.ui.components.CircularBottomDock
import io.aimobix.vpn.ui.components.LanternConfigsSheet
import io.aimobix.vpn.ui.components.MethodSettingsSheet
import io.aimobix.vpn.ui.components.MozillaBrowserSignIn
import io.aimobix.vpn.ui.components.MozillaAccountsDialog
import io.aimobix.vpn.ui.components.MozillaSignInDialog
import io.aimobix.vpn.ui.components.MethodsRibbon
import io.aimobix.vpn.ui.components.ProtonAccessFlowOverlay
import io.aimobix.vpn.ui.components.ProtonAccessStep
import io.aimobix.vpn.ui.components.ProtonAuthWebViewDialog
import io.aimobix.vpn.ui.components.SplashOverlay
import io.aimobix.vpn.ui.components.YouTubeChooserDialog
import io.aimobix.vpn.ui.screens.HomeScreen
import io.aimobix.vpn.ui.screens.SettingsScreen
import io.aimobix.vpn.ui.strings.AimobixLinks
import io.aimobix.vpn.ui.strings.copyFor
import io.aimobix.vpn.ui.theme.AimobixColors
import io.aimobix.vpn.worker.AdBlockUpdateWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AimobixRoot(
    preferencesStore: PreferencesStore,
    publicIpService: PublicIpService,
    engineUpdateRepository: EngineUpdateRepository,
    onSplashFinished: () -> Unit,
    onRequestConnect: (methodId: String, smartRouting: Boolean) -> Unit,
    onRequestDisconnect: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val settings by preferencesStore.settings.collectAsState()
    val vpnState by VpnStateBus.state.collectAsState()
    val telemetry by LiveTelemetryTracker.snapshot.collectAsState()
    // Read ONLY the selected method's snapshot — a background publish from any
    // other method (Lantern warm-up, Proton push) can never leak into this sheet.
    val configsByMethod by VpnStateBus.serverConfigsByMethod.collectAsState()
    val serverConfigs = configsByMethod[settings.selectedMethodId] ?: emptyList()
    val testingConfigsByMethod by VpnStateBus.testingConfigsByMethod.collectAsState()
    val isTestingConfigs = testingConfigsByMethod[settings.selectedMethodId] == true
    val testingServerTagsByMethod by VpnStateBus.testingServerTagsByMethod.collectAsState()
    val testingServerTags = testingServerTagsByMethod[settings.selectedMethodId].orEmpty()
    val selectedConfigTagsByMethod by VpnStateBus.selectedConfigTagsByMethod.collectAsState()
    val selectedConfigTag = selectedConfigTagsByMethod[settings.selectedMethodId] ?: LanternServers.AUTO_TAG
    val ipSignal by VpnStateBus.ipRefreshSignal.collectAsState()
    val manifest by engineUpdateRepository.manifest.collectAsState()
    val protonState by ProtonStore.uiState.collectAsState()

    val copy = copyFor(settings.language)
    val layoutDir = if (settings.language.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr

    var showSplash by remember { mutableStateOf(true) }
    var currentScreen by remember { mutableStateOf(AppScreen.HOME) }
    var methodsOpen by remember { mutableStateOf(false) }
    var configsOpen by remember { mutableStateOf(false) }
    var methodSettingsOpen by remember { mutableStateOf(false) }
    var mozAccountsOpen by remember { mutableStateOf(false) }
    var mozillaAccountCount by remember { mutableStateOf<Int?>(null) }
    var mozSignInOpen by remember { mutableStateOf(false) }
    var mozBrowserOpen by remember { mutableStateOf(false) }
    var mozillaAccountReady by remember { mutableStateOf(false) }
    var mozillaReadyTick by remember { mutableStateOf(0) }
    var protonAuthOpen by remember { mutableStateOf(false) }
    var protonAccountOpen by remember { mutableStateOf(false) }
    var customThemeOpen by remember { mutableStateOf(false) }
    var protonInitialUrl by remember { mutableStateOf("https://account.protonvpn.com/login") }
    var youtubeChooserOpen by remember { mutableStateOf(false) }

    // Immediately closes the app UI, synchronously persists the confirmed theme,
    // finishes applying the matching launcher icon, then exits cleanly for reopen.
    fun applyThemeAndCloseNow(
        chosen: AimobixThemePalette,
        customMono: Boolean = settings.customThemeMono,
        customPrimaryArgb: Int = settings.customThemePrimaryArgb,
        customSecondaryArgb: Int = settings.customThemeSecondaryArgb,
    ) {
        val appCtx = context.applicationContext
        if (chosen.id == "custom") {
            preferencesStore.setThemeImmediate(
                themeId = "custom",
                customMono = customMono,
                customPrimaryArgb = customPrimaryArgb,
                customSecondaryArgb = customSecondaryArgb,
            )
        } else {
            preferencesStore.setThemeImmediate(themeId = chosen.id)
        }
        AimobixColors.applyPalette(chosen)
        // Apply the launcher icon SYNCHRONOUSLY BEFORE finishing: if the activity is torn
        // down first, the process can be killed before the component state lands and the
        // icon silently stays on the previous/random color. One binder call (~ms) is safe
        // here — this action closes the app anyway.
        runCatching { AppIconSwitcher.applyIconForPalette(appCtx, chosen) }
            .onFailure { AppLog.warn(LogCategory.APP, "Icon apply failed: ${it.message}") }
        (context as? Activity)?.let { act ->
            runCatching { act.finishAndRemoveTask() }
                .onFailure { runCatching { act.finishAffinity() } }
        }
        Thread({
            runCatching { Thread.sleep(400L) }
            exitProcess(0)
        }, "aimobix-theme-apply").start()
    }

    // Guided Proton reachability / auto-connect-method flow
    var protonAccessStep by remember { mutableStateOf(ProtonAccessStep.IDLE) }
    var protonAccessError by remember { mutableStateOf("") }
    var protonFlowJob by remember { mutableStateOf<Job?>(null) }

    // Deferred settings apply notice (NO unwanted disconnect while editing Settings!)
    var pendingSettingsRestart by rememberSaveable { mutableStateOf(false) }
    var adBlockLiveNotice by remember { mutableStateOf(false) }

    val initialIp = remember { preferencesStore.getLastIp() }
    var ipInfo by remember {
        mutableStateOf(
            IpInfo(
                ip = initialIp.first,
                countryCode = initialIp.second,
                countryName = initialIp.third,
            )
        )
    }
    var ipRefreshJob by remember { mutableStateOf<Job?>(null) }

    val importConfigLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val imported = withContext(Dispatchers.IO) {
                runCatching {
                    val name = context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                    }.orEmpty().ifBlank { "imported.conf" }
                    val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val parsed = ProtonConfigBuilder.parseCustomConfig(name, raw)
                    if (parsed != null) {
                        ProtonStore.init(context)
                        ProtonStore.addCustomServer(parsed)
                        AppLog.info(LogCategory.PROTON, "Imported config: ${parsed.name} (${parsed.protocol.badge})")
                        true
                    } else {
                        AppLog.warn(LogCategory.PROTON, "Imported file was not a valid WireGuard .conf or OpenVPN .ovpn")
                        false
                    }
                }.getOrDefault(false)
            }
            if (imported) {
                AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
            }
        }
    }

    fun refreshIpNow(settleDelayMs: Long = 0L) {
        // A slow lookup from the previous engine must never overwrite the newer tunnel's result.
        ipRefreshJob?.cancel()
        ipRefreshJob = scope.launch {
            val vpnState = VpnStateBus.state.value
            if (vpnState.activeMethodId == GoogleScriptEngine.ID &&
                vpnState.phase == ConnectionPhase.CONNECTING) {
                ipInfo = IpInfo(isRefreshing = true)
                return@launch
            }
            val mozillaConnected = vpnState.phase == ConnectionPhase.CONNECTED &&
                vpnState.activeMethodId == MozillaEngine.ID
            // The app is excluded from Mozilla's VPN to prevent a loop. Its direct
            // IP is therefore NOT the VPN exit and must never be labelled as such.
            // Never keep a prior network's IP visible as the connected VPN exit.
            ipInfo = if (vpnState.phase == ConnectionPhase.CONNECTED) IpInfo(isRefreshing = true)
                     else ipInfo.copy(isRefreshing = true, errorMessage = null)
            if (settleDelayMs > 0L) delay(settleDelayMs)
            try {
                val fresh = if (vpnState.phase == ConnectionPhase.CONNECTED && vpnState.activeMethodId == "psiphon") {
                    (MethodRegistry.engineFor("psiphon") as io.aimobix.vpn.engine.psiphon.PsiphonEngine).readExitIp().getOrNull()
                        ?: IpInfo(errorMessage = "Psiphon exit IP unavailable")
                } else if (vpnState.phase == ConnectionPhase.CONNECTED && vpnState.activeMethodId == "tor") {
                    // The app UID bypasses the VPN: query only through the Tor SOCKS listener.
                    val engine = MethodRegistry.engineFor("tor") as? io.aimobix.vpn.engine.tor.TorEngine
                    engine?.readExitIp()?.getOrNull() ?: IpInfo(errorMessage = "Tor exit IP is not available yet")
                } else if (vpnState.phase == ConnectionPhase.CONNECTED &&
                    vpnState.activeMethodId == GoogleScriptEngine.ID
                ) {
                    // The app UID bypasses the TUN: exit address must come through the
                    // relay, not the physical line.
                    val engine = MethodRegistry.engineFor(GoogleScriptEngine.ID) as? GoogleScriptEngine
                    engine?.readExitIp(context)?.getOrNull()
                        ?: IpInfo(errorMessage = "Google Script exit IP is not available yet")
                } else if (mozillaConnected) {
                    val engine = MethodRegistry.engineFor(MozillaEngine.ID) as? MozillaEngine
                    var exit: IpInfo? = null
                    repeat(8) { attempt ->
                        if (exit == null) {
                            exit = engine?.readExitIp(context)?.getOrNull()
                            if (exit == null && attempt < 7) delay(2_000)
                        }
                    }
                    exit ?: IpInfo(errorMessage = "Mozilla exit IP is not available yet")
                } else {
                    // One blank answer must not leave the row empty until the user reconnects.
                    var last: IpInfo? = null
                    for (attempt in 0 until 3) {
                        val got = runCatching {
                            publicIpService.fetchCurrentIp(requireVpn = vpnState.phase == ConnectionPhase.CONNECTED)
                        }.getOrNull()
                        if (got != null) last = got
                        val hasAddress = got != null &&
                            (got.ip.isNotBlank() || got.ipV4.isNotBlank() || got.ipV6.isNotBlank())
                        if (hasAddress || attempt == 2) break
                        delay(1_500)
                    }
                    last ?: IpInfo(errorMessage = "Public IP is not available yet")
                }
                val live = VpnStateBus.state.value
                if (live.phase != vpnState.phase || live.activeMethodId != vpnState.activeMethodId ||
                    live.connectedAtEpochMs != vpnState.connectedAtEpochMs) return@launch
                ipInfo = if (fresh.ip.isNotBlank() || fresh.ipV4.isNotBlank() || fresh.ipV6.isNotBlank()) {
                    val primary = fresh.ip.ifBlank { fresh.ipV4.ifBlank { fresh.ipV6 } }
                    if (vpnState.phase != ConnectionPhase.CONNECTED || vpnState.activeMethodId != GoogleScriptEngine.ID)
                        preferencesStore.saveLastIp(primary, fresh.countryCode, fresh.countryName, fresh.city)
                    AppLog.info(
                        LogCategory.NET,
                        "Public IP updated -> $primary (${fresh.countryCode}) | v4=${fresh.ipV4} (${fresh.v4CountryCode}) v6=${fresh.ipV6} (${fresh.v6CountryCode})",
                    )
                    fresh.copy(ip = primary)
                } else {
                    ipInfo.copy(isRefreshing = false, errorMessage = fresh.errorMessage)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                AppLog.warn(LogCategory.NET, "Public IP lookup failed: ${error.message}")
                ipInfo = ipInfo.copy(isRefreshing = false, errorMessage = error.message)
            }
        }
    }

    val isConnected = vpnState.phase == ConnectionPhase.CONNECTED

    val hasSession = isConnected || vpnState.phase == ConnectionPhase.CONNECTING

    fun applySavedSettings() {
        if (!isConnected) return
        if (AimobixVpnService.applyPolicy(context, restartIfNeeded = true, methodId = vpnState.activeMethodId)) {
            pendingSettingsRestart = false
        } else {
            Toast.makeText(context, if (settings.language == AppLanguage.FA)
                "درخواست اتصال مجدد ارسال نشد" else "Could not request reconnect", Toast.LENGTH_LONG).show()
        }
    }

    fun leaveSettingsToHome() {
        methodsOpen = false
        configsOpen = false
        methodSettingsOpen = false
        currentScreen = AppScreen.HOME
    }

    fun startProtonAccessFlow() {
        protonFlowJob?.cancel()
        protonAccessError = ""
        protonAccessStep = ProtonAccessStep.CHECKING
        protonFlowJob = scope.launch {
            val check = ProtonReachabilityChecker.checkProtonAccess()
            if (check.reachable) {
                protonInitialUrl = check.matchedUrl.ifBlank { "https://account.protonvpn.com/login" }
                protonAccessStep = ProtonAccessStep.IDLE
                protonAuthOpen = true
            } else {
                protonAccessError = check.error
                protonAccessStep = ProtonAccessStep.UNREACHABLE_PROMPT
            }
        }
    }

    fun verifyTunnelAndOpenProton() {
        protonFlowJob?.cancel()
        protonAccessError = ""
        protonAccessStep = ProtonAccessStep.VERIFYING_DATA
        protonFlowJob = scope.launch {
            var opened = false
            var lastErr = ""
            repeat(3) { attempt ->
                val dataMs = ProtonReachabilityChecker.checkDataFlowMs()
                val protonCheck = ProtonReachabilityChecker.checkProtonAccess()
                if (protonCheck.reachable) {
                    protonInitialUrl = protonCheck.matchedUrl.ifBlank { "https://account.protonvpn.com/login" }
                    protonAccessStep = ProtonAccessStep.IDLE
                    protonAuthOpen = true
                    opened = true
                    return@repeat
                }
                lastErr = if (dataMs <= 0L) "No data flowing yet" else protonCheck.error
                if (attempt < 2) delay(2_500L)
            }
            if (!opened) {
                protonAccessError = lastErr
                protonAccessStep = ProtonAccessStep.STILL_UNREACHABLE
            }
        }
    }

    fun autoConnectMethodForProton(methodId: String) {
        protonFlowJob?.cancel()
        protonAccessError = ""
        preferencesStore.setSelectedMethod(methodId)
        protonAccessStep = ProtonAccessStep.CONNECTING_METHOD
        if (VpnStateBus.state.value.phase != ConnectionPhase.CONNECTED) {
            onRequestConnect(methodId, settings.smartRouting)
        }
        protonFlowJob = scope.launch {
            var waited = 0
            while (waited < 40) {
                val phase = VpnStateBus.state.value.phase
                if (phase == ConnectionPhase.CONNECTED) {
                    delay(1_200L)
                    verifyTunnelAndOpenProton()
                    return@launch
                }
                if (phase == ConnectionPhase.ERROR) {
                    protonAccessError = VpnStateBus.state.value.errorMessage.orEmpty()
                    protonAccessStep = ProtonAccessStep.STILL_UNREACHABLE
                    return@launch
                }
                delay(1_000L)
                waited++
            }
            protonAccessError = "Timed out waiting for method to connect"
            protonAccessStep = ProtonAccessStep.STILL_UNREACHABLE
        }
    }

    LaunchedEffect(Unit) {
        ProtonStore.init(context)
    }

    LaunchedEffect(vpnState.phase) {
        if (vpnState.phase == ConnectionPhase.DISCONNECTED || vpnState.phase == ConnectionPhase.DISCONNECTING ||
            vpnState.phase == ConnectionPhase.ERROR) {
            pendingSettingsRestart = false
        }
    }

    LaunchedEffect(adBlockLiveNotice) {
        if (adBlockLiveNotice) {
            delay(4_000L)
            adBlockLiveNotice = false
        }
    }

    LaunchedEffect(settings.selectedMethodId) {
        // If a removed method (e.g. the temporarily hidden DNS Scanner) is still the
        // persisted selection, snap back to the first available method.
        if (MethodRegistry.methods.none { it.id == settings.selectedMethodId }) {
            preferencesStore.setSelectedMethod(MethodRegistry.methods.first().id)
        } else if (MethodRegistry.engineFor(settings.selectedMethodId).capabilities.isVpnTunnel) {
            if (vpnState.phase == ConnectionPhase.DISCONNECTED || vpnState.phase == ConnectionPhase.ERROR) {
                val policy = MethodRegistry.engineFor(settings.selectedMethodId).capabilities.effectivePolicy(settings)
                GlobalDnsResolver.updateConfig(policy.dnsConfig)
                AdBlockRepository.setEnabled(policy.blockAds)
                if (policy.blockAds) scope.launch(Dispatchers.IO) { AdBlockRepository.init(context) }
            }
            AimobixVpnService.refreshServers(context, settings.selectedMethodId, fetchRemote = false)
        }
        refreshIpNow(settleDelayMs = 350L)
    }

    val googlePhase = vpnState.phase.takeIf { vpnState.activeMethodId == GoogleScriptEngine.ID }
    LaunchedEffect(ipSignal, googlePhase) {
        if (vpnState.activeMethodId == GoogleScriptEngine.ID &&
            vpnState.phase in listOf(ConnectionPhase.CONNECTING, ConnectionPhase.CONNECTED)) {
            ipRefreshJob?.cancel()
            ipInfo = IpInfo(isRefreshing = true)
            if (vpnState.phase == ConnectionPhase.CONNECTED) refreshIpNow(settleDelayMs = 450L)
            return@LaunchedEffect
        }
        if (ipSignal > 0L && (settings.autoRefreshIp || settings.selectedMethodId == MozillaEngine.ID ||
                vpnState.activeMethodId == MozillaEngine.ID)) {
            refreshIpNow(settleDelayMs = 450L)
        }
    }

    if (currentScreen == AppScreen.SETTINGS && !protonAuthOpen && protonAccessStep == ProtonAccessStep.IDLE) {
        BackHandler { leaveSettingsToHome() }
    }

    // Mozilla: the home screen shows sign-in until the core has a usable
    // account; the server configs appear right after sign-in/sign-up.
    LaunchedEffect(settings.selectedMethodId, mozillaReadyTick) {
        mozillaAccountReady = if (settings.selectedMethodId == MozillaEngine.ID) {
            (MethodRegistry.engineFor(MozillaEngine.ID) as? MozillaEngine)
                ?.hasUsableAccount(context) ?: false
        } else {
            true
        }
    }

    LaunchedEffect(settings.selectedMethodId, mozillaReadyTick) {
        if (settings.selectedMethodId != MozillaEngine.ID) {
            mozillaAccountCount = null
        } else {
            val engine = MethodRegistry.engineFor(MozillaEngine.ID) as? MozillaEngine
            while (true) {
                mozillaAccountCount = engine?.listAccounts(context)?.getOrNull()?.size
                delay(15_000)
            }
        }
    }

    val activeMethod = remember(settings.selectedMethodId) {
        MethodRegistry.descriptorFor(settings.selectedMethodId)
    }
    val helperMethodsForProton = remember {
        MethodRegistry.methods.filter { it.isAvailable && !it.isComingSoon && it.id != ProtonEngine.ID }
    }
    val isProtonSelected = activeMethod.id == ProtonEngine.ID

    val anyOverlayOpen = methodsOpen || configsOpen || methodSettingsOpen || youtubeChooserOpen ||
        mozAccountsOpen || mozSignInOpen || mozBrowserOpen || protonAuthOpen || protonAccessStep != ProtonAccessStep.IDLE
    val backdropBlurModifier = if (anyOverlayOpen && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Modifier.blur(18.dp)
    } else {
        Modifier
    }

    CompositionLocalProvider(LocalLayoutDirection provides layoutDir) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(backdropBlurModifier),
            ) {
                AmbientGlassBackdrop(isConnected = isConnected)

                AnimatedContent(
                    targetState = currentScreen,
                    transitionSpec = {
                        val forward = targetState == AppScreen.SETTINGS
                        val dir = if (forward) 1 else -1
                        (fadeIn(tween(240)) +
                            scaleIn(initialScale = 0.96f, animationSpec = tween(240)) +
                            slideInHorizontally(
                                initialOffsetX = { it / 7 * dir },
                                animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow),
                            )) togetherWith (
                            fadeOut(tween(160)) +
                                slideOutHorizontally(
                                    targetOffsetX = { -it / 7 * dir },
                                    animationSpec = tween(190),
                                )
                            )
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding(),
                    label = "screenSwitch",
                ) { screen ->
                    when (screen) {
                        AppScreen.HOME -> HomeScreen(
                            vpnState = vpnState,
                            ipInfo = ipInfo,
                            ipMethodName = if (vpnState.phase == ConnectionPhase.CONNECTED) {
                                val active = MethodRegistry.engineFor(vpnState.activeMethodId)
                                if (active is GoogleScriptEngine && active.hybridActive) "Google Script + Mozilla"
                                else active.descriptor.localizedName(settings.language)
                            } else if (settings.language.isRtl) {
                                "بدون VPN"
                            } else {
                                "No VPN"
                            },
                            otherActiveMethodName = if (vpnState.activeMethodId != settings.selectedMethodId &&
                                (vpnState.phase == ConnectionPhase.CONNECTED || vpnState.phase == ConnectionPhase.CONNECTING))
                                MethodRegistry.descriptorFor(vpnState.activeMethodId).localizedName(settings.language)
                            else null,
                            activeMethod = activeMethod,
                            configCount = serverConfigs.size,
                            isTestingConfigs = isTestingConfigs,
                            protonState = protonState,
                            telemetry = telemetry,
                            copy = copy,
                            language = settings.language,
                            mozillaAccountReady = mozillaAccountReady,
                            mozillaAccountCount = mozillaAccountCount,
                            onOpenMozillaAccounts = { mozAccountsOpen = true },
                            onChainConnect = { id ->
                                preferencesStore.setSelectedMethod(id)
                                onRequestConnect(id, settings.smartRouting)
                            },
                            onConnectToggle = {
                                when (vpnState.phase) {
                                    ConnectionPhase.CONNECTED, ConnectionPhase.CONNECTING -> {
                                        if (vpnState.activeMethodId != settings.selectedMethodId)
                                            onRequestConnect(settings.selectedMethodId, settings.smartRouting)
                                        else onRequestDisconnect()
                                    }
                                    ConnectionPhase.DISCONNECTING -> {
                                        // Cancel a pending method switch, even while the old tunnel tears down.
                                        onRequestDisconnect()
                                    }
                                    else -> {
                                        onRequestConnect(settings.selectedMethodId, settings.smartRouting)
                                    }
                                }
                            },
                            onRefreshIp = { refreshIpNow() },
                            onOpenConfigs = {
                                methodsOpen = false
                                methodSettingsOpen = false
                                configsOpen = true
                                AimobixVpnService.refreshServers(context, settings.selectedMethodId, fetchRemote = false)
                            },
                            onOpenMethodSettings = {
                                methodsOpen = false
                                configsOpen = false
                                methodSettingsOpen = true
                            },
                            onOpenProtonAuth = {
                                methodsOpen = false
                                configsOpen = false
                                methodSettingsOpen = false
                                startProtonAccessFlow()
                            },
                            onOpenProtonAccount = {
                                methodsOpen = false
                                configsOpen = false
                                methodSettingsOpen = false
                                protonAccountOpen = true
                            },
                            onOpenMethods = { methodsOpen = true },
                            onGitHubClick = { onOpenExternalUrl(AimobixLinks.GITHUB_URL) },
                            onTelegramClick = { onOpenExternalUrl(AimobixLinks.TELEGRAM_URL) },
                            onYouTubeClick = { youtubeChooserOpen = true },
                        )

                        AppScreen.SETTINGS -> SettingsScreen(
                            settings = settings,
                            pendingReconnect = pendingSettingsRestart && isConnected,
                            onApplySavedSettings = { applySavedSettings() },
                            adBlockLiveNotice = adBlockLiveNotice,
                            copy = copy,
                            onToggleAutoRefreshIp = { preferencesStore.setAutoRefreshIp(it) },
                            onChangeLanguage = { preferencesStore.setLanguage(it) },
                            onConfirmThemePreset = { palette ->
                                applyThemeAndCloseNow(palette)
                            },
                            onOpenCustomThemePicker = {
                                customThemeOpen = true
                            },
                            // Do NOT disconnect/restart VPN on settings changes — defer & notify on exit!
                            onChangeAppRoutingMode = { mode ->
                                preferencesStore.setAppRoutingMode(mode)
                                if (hasSession) pendingSettingsRestart = true
                            },
                            onUpdateExcludedPackages = { pkgs ->
                                preferencesStore.setExcludedPackages(pkgs)
                                if (hasSession) pendingSettingsRestart = true
                            },
                            onToggleBlockAds = { enabled ->
                                preferencesStore.setBlockAds(enabled)
                                if (!hasSession) AdBlockRepository.setEnabled(enabled)
                                if (enabled) {
                                    AdBlockUpdateWorker.schedule(context)
                                    scope.launch { AdBlockRepository.updateLists(context, "toggle-on") }
                                } else {
                                    AdBlockUpdateWorker.cancel(context)
                                }
                                if (hasSession) pendingSettingsRestart = true
                            },
                            // Explicit exception: updating Ads & Spam filter while connected applies LIVE right away!
                            onManualUpdateAdBlock = {
                                scope.launch {
                                    val before = AdBlockRepository.status.value.lastUpdatedEpochMs
                                    val updated = AdBlockRepository.updateLists(context, "manual")
                                    if (updated.lastUpdatedEpochMs > before) {
                                        adBlockLiveNotice = true
                                        val live = VpnStateBus.state.value
                                        if (live.phase == ConnectionPhase.CONNECTED && !pendingSettingsRestart &&
                                            live.activeMethodId == settings.selectedMethodId && updated.enabled
                                        ) AimobixVpnService.applyPolicy(context, methodId = live.activeMethodId)
                                    }
                                }
                            },
                            onUpdateDnsConfig = { newDns ->
                                preferencesStore.setDnsConfig(newDns)
                                if (hasSession) {
                                    pendingSettingsRestart = true
                                } else {
                                    GlobalDnsResolver.updateConfig(MethodRegistry.engineFor(settings.selectedMethodId).capabilities.effectiveDns(newDns))
                                }
                            },
                        )
                    }
                }
            }

            // Floating deferred-restart notice shown when user exits Settings after making changes
            AnimatedVisibility(
                visible = pendingSettingsRestart && isConnected && !anyOverlayOpen && currentScreen == AppScreen.HOME,
                enter = slideInVertically { -it } + fadeIn(tween(200)),
                exit = slideOutVertically { -it } + fadeOut(tween(160)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .zIndex(70f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0xFF1E1912).copy(alpha = 0.94f))
                        .border(0.9.dp, AimobixColors.AmberGold.copy(alpha = 0.55f), RoundedCornerShape(18.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = MethodRegistry.descriptorFor(vpnState.activeMethodId).localizedName(settings.language) +
                            " · " + copy.pendingReconnectBanner,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.AmberGold,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    Text(
                        text = if (settings.language == AppLanguage.FA) "اعمال و اتصال مجدد" else "Apply & reconnect",
                        color = AimobixColors.ConnectedGreen,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable { applySavedSettings() }.padding(8.dp),
                    )
                    Text(
                        text = "×",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.TextPrimary,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.12f))
                            .clickable { pendingSettingsRestart = false }
                            .padding(horizontal = 8.dp, vertical = 1.dp),
                    )
                }
            }

            // Shared Configs Sheet (Lantern AND Proton WireGuard / OpenVPN UDP / OpenVPN TCP!)
            LanternConfigsSheet(
                visible = configsOpen,
                configs = serverConfigs,
                selectedTag = selectedConfigTag,
                isTesting = isTestingConfigs,
                testingTags = testingServerTags,
                copy = copy,
                isProtonMode = isProtonSelected,
                isMozillaMode = activeMethod.id == MozillaEngine.ID,
                activeConfigTag = if (
                    isProtonSelected && vpnState.phase == ConnectionPhase.CONNECTED &&
                        vpnState.activeMethodId == ProtonEngine.ID
                ) vpnState.activeConfigTag else "",
                onSelectConfig = { tag ->
                    AimobixVpnService.selectServer(context, settings.selectedMethodId, tag)
                    if (hasSession && vpnState.activeMethodId == MozillaEngine.ID && settings.selectedMethodId == MozillaEngine.ID) {
                        pendingSettingsRestart = true
                    }
                    if (isConnected && settings.autoRefreshIp) {
                        refreshIpNow(settleDelayMs = 850L)
                    }
                },
                onSelectAutoConfig = { protocolFilter ->
                    AimobixVpnService.selectServer(
                        context,
                        settings.selectedMethodId,
                        LanternServers.AUTO_TAG,
                        protocolFilter,
                    )
                    if (hasSession && vpnState.activeMethodId == MozillaEngine.ID && settings.selectedMethodId == MozillaEngine.ID) {
                        pendingSettingsRestart = true
                    }
                    if (isConnected && settings.autoRefreshIp) {
                        refreshIpNow(settleDelayMs = 850L)
                    }
                },
                onProtocolFilterChange = { protocolFilter ->
                    // Persist the tab choice right away so the next Connect (and any
                    // Auto-row connect) uses the OpenVPN/WireGuard tab the user sees.
                    if (isProtonSelected) {
                        runCatching {
                            ProtonStore.init(context.applicationContext)
                            ProtonStore.setSelectedProtocolFilter(protocolFilter)
                        }
                    }
                },
                onManualUpdate = { protocolFilter ->
                    AimobixVpnService.refreshServers(
                        context = context,
                        methodId = settings.selectedMethodId,
                        fetchRemote = true,
                        protocolFilter = protocolFilter,
                    )
                },
                onTestAll = when {
                    isProtonSelected -> { protocolFilter -> AimobixVpnService.testServers(context, ProtonEngine.ID, protocolFilter) }
                    else -> null
                },
                onTestSingle = when {
                    isProtonSelected -> { tag -> AimobixVpnService.testSingleServer(context, ProtonEngine.ID, tag) }
                    else -> null
                },
                onExportOvpn = if (isProtonSelected) {
                    { tag ->
                        val srv = ProtonStore.getServers().firstOrNull { it.tag == tag }
                        val session = ProtonStore.getSession()
                        val exportReady = srv != null && (srv.isCustomImported || (session.isLoggedIn && (isConnected || protonState.hasRealOvpnCert)))
                        if (srv == null) {
                            // no-op
                        } else if (!exportReady) {
                            Toast.makeText(context, copy.protonConnectFirstToExport, Toast.LENGTH_LONG).show()
                        } else {
                            val isWg = srv.protocol == ProtonProtocol.WIREGUARD
                            val payload = if (isWg) {
                                ProtonConfigBuilder.buildWireGuardConf(
                                    server = srv,
                                    session = session,
                                    policy = MethodRegistry.engineFor(ProtonEngine.ID).capabilities.effectivePolicy(settings),
                                    mtu = settings.protonSettings.mtuOverride.takeIf { it in 1280..1500 } ?: 1280,
                                    selfPackage = context.packageName,
                                )
                            } else {
                                ProtonConfigBuilder.buildOpenVpnProfile(
                                    server = srv,
                                    settings = settings.protonSettings,
                                    session = session,
                                )
                            }
                            val safeBase = srv.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(40).ifBlank { srv.tag }
                            val safeName = if (isWg) {
                                "wg_${safeBase}.conf"
                            } else {
                                val suffix = if (srv.protocol == ProtonProtocol.OPENVPN_TCP) "tcp" else "udp"
                                "proton_${safeBase}_${suffix}.ovpn"
                            }
                            val mime = if (isWg) "text/plain" else "application/x-openvpn-profile"
                            val file = ProtonStore.writeExportFile(safeName, payload)
                            val shared = if (file != null) {
                                runCatching {
                                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = mime
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        putExtra(Intent.EXTRA_SUBJECT, safeName)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(Intent.createChooser(send, safeName))
                                    true
                                }.getOrDefault(false)
                            } else false
                            if (!shared) {
                                val fallback = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, safeName)
                                    putExtra(Intent.EXTRA_TEXT, payload)
                                }
                                runCatching { context.startActivity(Intent.createChooser(fallback, safeName)) }
                            }
                        }
                    }
                } else null,
                onDismiss = { configsOpen = false },
            )

            // Per-method settings sheet (deferred notice on close when connected!)
            MethodSettingsSheet(
                visible = methodSettingsOpen,
                activeMethod = activeMethod,
                language = settings.language,
                smartRouting = settings.smartRouting,
                protonSettings = settings.protonSettings,
                protonState = protonState,
                isProtonConnected = isConnected && vpnState.activeMethodId == ProtonEngine.ID,
                mozillaSettings = settings.mozillaSettings,
                onTorSettingsChanged = {
                    if (hasSession && vpnState.activeMethodId == "tor") pendingSettingsRestart = true
                },
                onGoogleScriptSettingsChanged = {
                    if (hasSession && vpnState.activeMethodId == GoogleScriptEngine.ID) {
                        pendingSettingsRestart = true
                    }
                },
                onPsiphonReconnect = {
                    methodSettingsOpen = false
                    if (vpnState.activeMethodId == "psiphon") applySavedSettings()
                },
                onTorReconnect = {
                    methodSettingsOpen = false
                    if (vpnState.activeMethodId == "tor") applySavedSettings()
                },
                onUpdateMozillaSettings = { updated ->
                    preferencesStore.setMozillaSettings(updated)
                    // Save locally; avoid restarting the native core under a live TUN.
                    // The connection startup applies the latest complete settings atomically.
                    if (hasSession && vpnState.activeMethodId == MozillaEngine.ID) {
                        pendingSettingsRestart = true
                    }
                },
                copy = copy,
                onToggleSmartRouting = { enabled ->
                    preferencesStore.setSmartRouting(enabled)
                    if (hasSession && vpnState.activeMethodId == "lantern") pendingSettingsRestart = true
                },
                onUpdateProtonSettings = { updated ->
                    preferencesStore.setProtonSettings(updated)
                    AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                    if (hasSession && vpnState.activeMethodId == ProtonEngine.ID) pendingSettingsRestart = true
                },
                onOpenProtonAuth = {
                    methodSettingsOpen = false
                    startProtonAccessFlow()
                },
                onImportProtonConfig = {
                    runCatching { importConfigLauncher.launch(arrayOf("*/*")) }
                },
                onLogoutProton = {
                    scope.launch {
                        if (hasSession && vpnState.activeMethodId == ProtonEngine.ID) onRequestDisconnect()
                        ProtonApiClient.fullLogout(context)
                        AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                        val msg = if (settings.language == AppLanguage.FA) {
                            "از حساب فعال خارج شدید؛ نشست و کلیدهای آن و کوکی‌های مرورگر پاک شدند؛ حساب‌های دیگر باقی ماندند"
                        } else {
                            "Signed out of the active account; its session, keys, and browser cookies were cleared. Other accounts remain saved."
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                },
                onSyncProtonIpv6 = {
                    scope.launch {
                        val s = ProtonStore.getSession()
                        val res = ProtonApiClient.syncAccountConfigs(s, settings.protonSettings)
                        AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                        if (res.ok) {
                            val msg = if (settings.language == AppLanguage.FA) {
                                "دریافت موفق: ${res.wgCount} سرور WG (${res.ipv6Count} دارای IPv6 Stealth)"
                            } else {
                                "Synced ${res.wgCount} WG servers (${res.ipv6Count} with IPv6 Stealth)"
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        } else {
                            // Direct API unreachable (ISP block / expired cookie): bridge automatically to Lantern + WebView (?WithIpV6=1)!
                            val msg = if (settings.language == AppLanguage.FA) {
                                "API مستقیم پروتون پاسخ نداد — در حال باز کردن همگام‌سازی از طریق لنترن/وب…"
                            } else {
                                "Direct Proton API unreachable — opening Lantern/WebView sync…"
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            methodSettingsOpen = false
                            startProtonAccessFlow()
                        }
                    }
                },
                onRenewProtonCert = {
                    scope.launch {
                        val s = ProtonStore.getSession()
                        val (updated, err) = ProtonApiClient.registerCertificate(s, settings.protonSettings)
                        val msg = if (err == null && updated.hasValidCert && updated.certUsedDefaults) {
                            if (settings.language == AppLanguage.FA) "پروتون گواهی را با تنظیمات پیش‌فرض صادر کرد."
                            else "Proton issued a certificate with server defaults."
                        } else if (err == null && updated.hasValidCert) {
                            if (settings.language == AppLanguage.FA) "گواهی WireGuard با تنظیمات جدید تمدید شد"
                            else "WireGuard certificate renewed with current settings"
                        } else {
                            err ?: "Certificate renewal failed"
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        if (err == null && hasSession && vpnState.activeMethodId == ProtonEngine.ID) pendingSettingsRestart = true
                    }
                },
                onResetProtonRoutes = {
                    io.aimobix.vpn.engine.proton.ProtonStealthRelay.clearRouteCache(context)
                    val msg = if (settings.language == AppLanguage.FA) "کش مسیرهای Stealth / UDP پاک شد"
                    else "Cleared Stealth / UDP route cache"
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                },
                onDismiss = { methodSettingsOpen = false },
            )

            MozillaAccountsDialog(
                visible = mozAccountsOpen,
                language = settings.language,
                onAdd = { mozAccountsOpen = false; mozSignInOpen = true },
                onChanged = { mozillaReadyTick++ },
                onDismiss = { mozAccountsOpen = false },
            )

            MozillaSignInDialog(
                visible = mozSignInOpen,
                language = settings.language,
                onSignedIn = {
                    mozSignInOpen = false
                    mozillaReadyTick++
                },
                onDismiss = { mozSignInOpen = false },
                onOpenBrowser = {
                    mozSignInOpen = false
                    mozBrowserOpen = true
                },
            )

            MozillaBrowserSignIn(
                visible = mozBrowserOpen,
                language = settings.language,
                onSignedIn = {
                    mozBrowserOpen = false
                    mozillaReadyTick++
                },
                onDismiss = { mozBrowserOpen = false },
                onUseForm = {
                    mozBrowserOpen = false
                    mozSignInOpen = true
                },
            )

            // Dedicated crash-free Proton Account modal (masked fields + eye toggles + logout!)
            ProtonAccountOverlay(
                visible = protonAccountOpen,
                protonState = protonState,
                language = settings.language,
                onSelectAccount = { accountId ->
                    if (hasSession && vpnState.activeMethodId == ProtonEngine.ID) onRequestDisconnect()
                    if (ProtonStore.selectAccount(accountId)) {
                        AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                    }
                },
                onAddAccount = {
                    protonAccountOpen = false
                    if (hasSession && vpnState.activeMethodId == ProtonEngine.ID) onRequestDisconnect()
                    ProtonStore.beginAddAccountLogin()
                    startProtonAccessFlow()
                },
                onLogout = {
                    protonAccountOpen = false
                    scope.launch {
                        if (hasSession && vpnState.activeMethodId == ProtonEngine.ID) onRequestDisconnect()
                        ProtonApiClient.fullLogout(context)
                        AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                        val msg = if (settings.language == AppLanguage.FA) {
                            "از حساب فعال خارج شدید؛ نشست و کلیدهای آن و کوکی‌های مرورگر پاک شدند؛ حساب‌های دیگر باقی ماندند"
                        } else {
                            "Signed out of the active account; its session, keys, and browser cookies were cleared. Other accounts remain saved."
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                },
                onDismiss = { protonAccountOpen = false },
            )

            // Full-spectrum HSV Custom Theme Studio (Mono or Dual-Tone)
            // Tapping Confirm closes the app immediately and finishes applying theme + icon.
            CustomThemePickerOverlay(
                visible = customThemeOpen,
                initialMono = settings.customThemeMono,
                initialPrimaryArgb = settings.customThemePrimaryArgb,
                initialSecondaryArgb = settings.customThemeSecondaryArgb,
                language = settings.language,
                onApply = { isMono, c1Argb, c2Argb ->
                    customThemeOpen = false
                    val chosen = AimobixThemePalettes.buildCustom(
                        isMono = isMono,
                        primaryColor = Color(c1Argb),
                        secondaryColor = Color(c2Argb),
                    )
                    applyThemeAndCloseNow(
                        chosen = chosen,
                        customMono = isMono,
                        customPrimaryArgb = c1Argb,
                        customSecondaryArgb = c2Argb,
                    )
                },
                onDismiss = { customThemeOpen = false },
            )

            // Guided Proton reachability -> method picker -> auto-connect -> verify -> WebView
            ProtonAccessFlowOverlay(
                step = protonAccessStep,
                availableMethods = helperMethodsForProton,
                language = settings.language,
                errorDetail = protonAccessError,
                copy = copy,
                onConfirmTurnOnMethod = {
                    protonAccessStep = ProtonAccessStep.PICK_METHOD
                },
                onSelectMethod = { methodId ->
                    autoConnectMethodForProton(methodId)
                },
                onRetryVerify = { verifyTunnelAndOpenProton() },
                onOpenBrowser = {
                    protonAccessStep = ProtonAccessStep.IDLE
                    if (ProtonStore.hasPendingAccountLogin()) ProtonStore.cancelPendingAccountLogin()
                    onOpenExternalUrl("https://account.protonvpn.com/login")
                },
                onCancel = {
                    protonFlowJob?.cancel()
                    protonAccessStep = ProtonAccessStep.IDLE
                    if (ProtonStore.hasPendingAccountLogin()) ProtonStore.cancelPendingAccountLogin()
                },
            )

            // Full-screen in-hierarchy Proton WebView (NO Dialog!)
            ProtonAuthWebViewDialog(
                visible = protonAuthOpen,
                initialUrl = protonInitialUrl,
                language = settings.language,
                protonSettings = settings.protonSettings,
                copy = copy,
                onSyncCompleted = { _, res ->
                    if (res.ok && ProtonStore.hasPendingAccountLogin()) {
                        if (hasSession && vpnState.activeMethodId == ProtonEngine.ID) onRequestDisconnect()
                        ProtonStore.completePendingAccountLogin()
                    }
                    AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                    if (res.ok) {
                        AimobixVpnService.testServers(context, ProtonEngine.ID, ProtonProtocol.WIREGUARD.key)
                    }
                },
                onConfigImported = {
                    AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                },
                onDismiss = {
                    protonAuthOpen = false
                    val cancelledAddAccount = ProtonStore.hasPendingAccountLogin()
                    if (cancelledAddAccount) ProtonStore.cancelPendingAccountLogin()
                    if (!cancelledAddAccount && ProtonStore.getServers().isNotEmpty()) {
                        preferencesStore.setSelectedMethod(ProtonEngine.ID)
                        AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                        configsOpen = true
                    }
                },
            )

            MethodsRibbon(
                visible = methodsOpen,
                methods = MethodRegistry.methods,
                selectedMethodId = settings.selectedMethodId,
                manifest = manifest,
                coreBundled = vpnState.coreBundled,
                language = settings.language,
                copy = copy,
                onSelectMethod = { id ->
                    preferencesStore.setSelectedMethod(id)
                    methodsOpen = false
                },
                onDismiss = { methodsOpen = false },
            )

            // Hide bottom dock while the full-screen Proton WebView is visible
            if (!protonAuthOpen) {
                CircularBottomDock(
                    currentScreen = currentScreen,
                    methodsOpen = methodsOpen,
                    copy = copy,
                    onHomeClick = { leaveSettingsToHome() },
                    onCenterAClick = {
                        configsOpen = false
                        methodSettingsOpen = false
                        methodsOpen = !methodsOpen
                    },
                    onSettingsClick = {
                        methodsOpen = false
                        configsOpen = false
                        methodSettingsOpen = false
                        currentScreen = AppScreen.SETTINGS
                    },
                    onSwipeUpPopup = {
                        configsOpen = false
                        methodSettingsOpen = false
                        methodsOpen = true
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding(),
                )
            }

            YouTubeChooserDialog(
                visible = youtubeChooserOpen,
                copy = copy,
                onSelectUrl = { url ->
                    youtubeChooserOpen = false
                    onOpenExternalUrl(url)
                },
                onDismiss = { youtubeChooserOpen = false },
            )

            if (showSplash) {
                SplashOverlay(
                    onFinished = {
                        showSplash = false
                        onSplashFinished()
                    },
                )
            }
        }
    }
}
