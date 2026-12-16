package io.aimobix.vpn.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.data.EngineUpdateRepository
import io.aimobix.vpn.data.PreferencesStore
import io.aimobix.vpn.data.PublicIpService
import io.aimobix.vpn.engine.GlobalDnsResolver
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.ProtonApiClient
import io.aimobix.vpn.engine.ProtonConfigBuilder
import io.aimobix.vpn.engine.ProtonEngine
import io.aimobix.vpn.engine.ProtonStore
import io.aimobix.vpn.model.AppScreen
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AimobixVpnService
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.components.AmbientGlassBackdrop
import io.aimobix.vpn.ui.components.CircularBottomDock
import io.aimobix.vpn.ui.components.LanternConfigsSheet
import io.aimobix.vpn.ui.components.MethodSettingsSheet
import io.aimobix.vpn.ui.components.MethodsRibbon
import io.aimobix.vpn.ui.components.ProtonAuthWebViewDialog
import io.aimobix.vpn.ui.components.SplashOverlay
import io.aimobix.vpn.ui.components.YouTubeChooserDialog
import io.aimobix.vpn.ui.screens.HomeScreen
import io.aimobix.vpn.ui.screens.SettingsScreen
import io.aimobix.vpn.ui.strings.AimobixLinks
import io.aimobix.vpn.ui.strings.copyFor
import io.aimobix.vpn.worker.AdBlockUpdateWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    val serverConfigs by VpnStateBus.serverConfigs.collectAsState()
    val isTestingConfigs by VpnStateBus.isTestingConfigs.collectAsState()
    val testingServerTags by VpnStateBus.testingServerTags.collectAsState()
    val selectedConfigTag by VpnStateBus.selectedConfigTag.collectAsState()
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
    var protonAuthOpen by remember { mutableStateOf(false) }
    var youtubeChooserOpen by remember { mutableStateOf(false) }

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
        scope.launch {
            ipInfo = ipInfo.copy(isRefreshing = true, errorMessage = null)
            if (settleDelayMs > 0L) delay(settleDelayMs)
            val fresh = publicIpService.fetchCurrentIp()
            ipInfo = if (fresh.ip.isNotBlank()) {
                preferencesStore.saveLastIp(fresh.ip, fresh.countryCode, fresh.countryName, fresh.city)
                AppLog.info(LogCategory.NET, "Public IP updated -> ${fresh.ip} (${fresh.countryCode})")
                fresh
            } else {
                ipInfo.copy(isRefreshing = false, errorMessage = fresh.errorMessage)
            }
        }
    }

    LaunchedEffect(Unit) {
        ProtonStore.init(context)
        refreshIpNow()
    }

    // Keep Configs list in sync whenever the user switches active method (Lantern <-> Proton)
    LaunchedEffect(settings.selectedMethodId) {
        AimobixVpnService.refreshServers(context, settings.selectedMethodId, fetchRemote = false)
    }

    LaunchedEffect(ipSignal) {
        if (ipSignal > 0L && settings.autoRefreshIp) {
            refreshIpNow(settleDelayMs = 450L)
        }
    }

    val activeMethod = remember(settings.selectedMethodId) {
        MethodRegistry.descriptorFor(settings.selectedMethodId)
    }
    val isProtonSelected = activeMethod.id == ProtonEngine.ID

    val isConnected = vpnState.phase == ConnectionPhase.CONNECTED
    val anyOverlayOpen = methodsOpen || configsOpen || methodSettingsOpen || youtubeChooserOpen || protonAuthOpen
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
                            activeMethod = activeMethod,
                            configCount = serverConfigs.size,
                            isTestingConfigs = isTestingConfigs,
                            protonState = protonState,
                            language = settings.language,
                            copy = copy,
                            onConnectToggle = {
                                when (vpnState.phase) {
                                    ConnectionPhase.CONNECTED -> onRequestDisconnect()
                                    ConnectionPhase.CONNECTING -> {
                                        val elapsed = System.currentTimeMillis() - VpnStateBus.lastConnectAttemptMs
                                        if (elapsed >= 1_500L) {
                                            onRequestDisconnect()
                                        } else {
                                            ConnectTrace.record("Ignored rapid double-tap (${elapsed}ms)")
                                        }
                                    }
                                    ConnectionPhase.DISCONNECTING -> {
                                        ConnectTrace.record("Disconnect already in progress")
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
                                protonAuthOpen = true
                            },
                            onGitHubClick = { onOpenExternalUrl(AimobixLinks.GITHUB_URL) },
                            onTelegramClick = { onOpenExternalUrl(AimobixLinks.TELEGRAM_URL) },
                            onYouTubeClick = { youtubeChooserOpen = true },
                        )

                        AppScreen.SETTINGS -> SettingsScreen(
                            settings = settings,
                            copy = copy,
                            onToggleAutoRefreshIp = { preferencesStore.setAutoRefreshIp(it) },
                            onChangeLanguage = { preferencesStore.setLanguage(it) },
                            onToggleGamingMode = { enabled ->
                                preferencesStore.setGamingMode(enabled)
                                if (isConnected) {
                                    AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                                }
                            },
                            onSelectGamingDns = { dnsId ->
                                preferencesStore.setGamingDnsId(dnsId)
                                if (isConnected && settings.gamingMode) {
                                    AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                                }
                            },
                            onUpdateGamingDirectPackages = { pkgs ->
                                preferencesStore.setGamingDirectPackages(pkgs)
                                if (isConnected && settings.gamingMode) {
                                    AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                                }
                            },
                            onChangeAppRoutingMode = { mode ->
                                preferencesStore.setAppRoutingMode(mode)
                                if (isConnected) {
                                    AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                                }
                            },
                            onUpdateExcludedPackages = { pkgs ->
                                preferencesStore.setExcludedPackages(pkgs)
                                if (isConnected) {
                                    AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                                }
                            },
                            onToggleBlockAds = { enabled ->
                                preferencesStore.setBlockAds(enabled)
                                AdBlockRepository.setEnabled(enabled)
                                if (enabled) {
                                    AdBlockUpdateWorker.schedule(context)
                                    scope.launch {
                                        AdBlockRepository.updateLists(context, "toggle-on")
                                        if (isConnected) {
                                            AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                                        }
                                    }
                                } else {
                                    AdBlockUpdateWorker.cancel(context)
                                    if (isConnected) {
                                        AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                                    }
                                }
                            },
                            onManualUpdateAdBlock = {
                                scope.launch {
                                    AdBlockRepository.updateLists(context, "manual")
                                    if (isConnected) {
                                        AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                                    }
                                }
                            },
                            onUpdateDnsConfig = { newDns ->
                                preferencesStore.setDnsConfig(newDns)
                                GlobalDnsResolver.updateConfig(newDns)
                                if (isConnected) {
                                    AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                                }
                            },
                        )
                    }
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
                onSelectConfig = { tag ->
                    AimobixVpnService.selectServer(context, settings.selectedMethodId, tag)
                    if (isConnected && settings.autoRefreshIp) {
                        refreshIpNow(settleDelayMs = 850L)
                    }
                },
                onManualUpdate = {
                    AimobixVpnService.refreshServers(context, settings.selectedMethodId, fetchRemote = true)
                },
                onTestAll = if (isProtonSelected) {
                    { AimobixVpnService.testServers(context, ProtonEngine.ID) }
                } else null,
                onTestSingle = if (isProtonSelected) {
                    { tag -> AimobixVpnService.testSingleServer(context, ProtonEngine.ID, tag) }
                } else null,
                onExportOvpn = if (isProtonSelected) {
                    { tag ->
                        val srv = ProtonStore.getServers().firstOrNull { it.tag == tag }
                        if (srv != null) {
                            val ovpn = ProtonConfigBuilder.buildOpenVpnProfile(
                                server = srv,
                                settings = settings.protonSettings,
                                session = ProtonStore.getSession(),
                            )
                            val suffix = if (srv.protocol == io.aimobix.vpn.engine.ProtonProtocol.OPENVPN_TCP) "tcp" else "udp"
                            val safeName = "${srv.name}_${suffix}".replace(Regex("[^a-zA-Z0-9_-]"), "_") + ".ovpn"
                            val file = ProtonStore.writeExportFile(safeName, ovpn)
                            val shared = if (file != null) {
                                runCatching {
                                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "application/x-openvpn-profile"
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
                                    putExtra(Intent.EXTRA_TEXT, ovpn)
                                }
                                runCatching { context.startActivity(Intent.createChooser(fallback, safeName)) }
                            }
                        }
                    }
                } else null,
                onDismiss = { configsOpen = false },
            )

            // Per-method settings sheet (Lantern Smart Routing; Proton NetShield/NAT/Keepalive/Import/Logout)
            MethodSettingsSheet(
                visible = methodSettingsOpen,
                activeMethod = activeMethod,
                language = settings.language,
                smartRouting = settings.smartRouting,
                protonSettings = settings.protonSettings,
                protonState = protonState,
                copy = copy,
                onToggleSmartRouting = { enabled ->
                    preferencesStore.setSmartRouting(enabled)
                    if (isConnected) {
                        AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                    }
                },
                onUpdateProtonSettings = { updated ->
                    preferencesStore.setProtonSettings(updated)
                    if (isConnected && isProtonSelected) {
                        AimobixVpnService.applyPolicy(context, restartIfNeeded = true)
                    }
                },
                onOpenProtonAuth = {
                    methodSettingsOpen = false
                    protonAuthOpen = true
                },
                onImportProtonConfig = {
                    runCatching { importConfigLauncher.launch(arrayOf("*/*")) }
                },
                onLogoutProton = {
                    ProtonStore.clearSession()
                    AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                },
                onDismiss = { methodSettingsOpen = false },
            )

            // In-app Proton VPN WebView signup/login -> `/downloads` full WG + OpenVPN UDP/TCP auto-sync!
            ProtonAuthWebViewDialog(
                visible = protonAuthOpen,
                language = settings.language,
                protonSettings = settings.protonSettings,
                copy = copy,
                onSyncCompleted = { _, res ->
                    AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                    if (res.ok) {
                        AimobixVpnService.testServers(context, ProtonEngine.ID)
                    }
                },
                onConfigImported = {
                    AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                },
                onDismiss = {
                    protonAuthOpen = false
                    if (ProtonStore.getServers().isNotEmpty()) {
                        preferencesStore.setSelectedMethod(ProtonEngine.ID)
                        AimobixVpnService.refreshServers(context, ProtonEngine.ID, fetchRemote = false)
                        configsOpen = true
                    }
                },
            )

            // Method selector sheet (strictly single-language method name only!)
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

            CircularBottomDock(
                currentScreen = currentScreen,
                methodsOpen = methodsOpen,
                copy = copy,
                onHomeClick = {
                    methodsOpen = false
                    configsOpen = false
                    methodSettingsOpen = false
                    currentScreen = AppScreen.HOME
                },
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
