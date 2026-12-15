package io.aimobix.vpn.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import io.aimobix.vpn.data.EngineUpdateRepository
import io.aimobix.vpn.data.PreferencesStore
import io.aimobix.vpn.data.PublicIpService
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.model.AppScreen
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.components.CircularBottomDock
import io.aimobix.vpn.ui.components.MethodsRibbon
import io.aimobix.vpn.ui.components.SplashOverlay
import io.aimobix.vpn.ui.screens.HomeScreen
import io.aimobix.vpn.ui.screens.SettingsScreen
import io.aimobix.vpn.ui.strings.copyFor
import io.aimobix.vpn.ui.theme.AimobixColors
import io.aimobix.vpn.worker.EngineUpdateWorker
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val settings by preferencesStore.settings.collectAsState()
    val vpnState by VpnStateBus.state.collectAsState()
    val ipSignal by VpnStateBus.ipRefreshSignal.collectAsState()
    val manifest by engineUpdateRepository.manifest.collectAsState()
    val isCheckingEngine by engineUpdateRepository.isChecking.collectAsState()

    val copy = copyFor(settings.language)
    val layoutDir = if (settings.language.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr

    var showSplash by remember { mutableStateOf(true) }
    var currentScreen by remember { mutableStateOf(AppScreen.HOME) }
    var methodsOpen by remember { mutableStateOf(false) }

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

    fun refreshIpNow(settleDelayMs: Long = 0L) {
        scope.launch {
            ipInfo = ipInfo.copy(isRefreshing = true, errorMessage = null)
            if (settleDelayMs > 0L) delay(settleDelayMs)
            val fresh = publicIpService.fetchCurrentIp()
            ipInfo = if (fresh.ip.isNotBlank()) {
                preferencesStore.saveLastIp(fresh.ip, fresh.countryCode, fresh.countryName, fresh.city)
                fresh
            } else {
                ipInfo.copy(isRefreshing = false, errorMessage = fresh.errorMessage)
            }
        }
    }

    // Initial public IP check on launch
    LaunchedEffect(Unit) {
        refreshIpNow()
    }

    // Immediately re-fetch public IP whenever VPN connects or disconnects
    LaunchedEffect(ipSignal) {
        if (ipSignal > 0L && settings.autoRefreshIp) {
            refreshIpNow(settleDelayMs = 450L)
        }
    }

    val activeMethod = remember(settings.selectedMethodId) {
        MethodRegistry.descriptorFor(settings.selectedMethodId)
    }

    CompositionLocalProvider(LocalLayoutDirection provides layoutDir) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xFF0E0804),
                            AimobixColors.Obsidian,
                            Color(0xFF030305),
                        )
                    )
                ),
        ) {
            // Main screens with smooth spring transitions
            AnimatedContent(
                targetState = currentScreen,
                transitionSpec = {
                    val forward = targetState == AppScreen.SETTINGS
                    val dir = if (forward) 1 else -1
                    (fadeIn(tween(260)) + slideInHorizontally(
                        initialOffsetX = { it / 6 * dir },
                        animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow),
                    )) togetherWith (fadeOut(tween(180)) + slideOutHorizontally(
                        targetOffsetX = { -it / 6 * dir },
                        animationSpec = tween(220),
                    ))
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
                        language = settings.language,
                        copy = copy,
                        onConnectToggle = {
                            if (vpnState.phase == ConnectionPhase.CONNECTED ||
                                vpnState.phase == ConnectionPhase.CONNECTING
                            ) {
                                onRequestDisconnect()
                            } else {
                                onRequestConnect(settings.selectedMethodId, settings.smartRouting)
                            }
                        },
                        onRefreshIp = { refreshIpNow() },
                        onOpenMethods = { methodsOpen = true },
                    )

                    AppScreen.SETTINGS -> SettingsScreen(
                        settings = settings,
                        manifest = manifest,
                        isCheckingEngine = isCheckingEngine,
                        coreBundled = vpnState.coreBundled,
                        copy = copy,
                        onToggleDailySync = { enabled ->
                            preferencesStore.setDailyEngineSync(enabled)
                            if (enabled) EngineUpdateWorker.schedule(context) else EngineUpdateWorker.cancel(context)
                        },
                        onToggleSmartRouting = { preferencesStore.setSmartRouting(it) },
                        onToggleAutoRefreshIp = { preferencesStore.setAutoRefreshIp(it) },
                        onChangeLanguage = { preferencesStore.setLanguage(it) },
                        onCheckEngineNow = {
                            scope.launch { engineUpdateRepository.syncDailyManifest() }
                        },
                        onOpenReleases = onOpenExternalUrl,
                    )
                }
            }

            // Linear left-anchored cascading Methods Ribbon triggered by center "A" button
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

            // Rounded circular floating bottom dock
            CircularBottomDock(
                currentScreen = currentScreen,
                methodsOpen = methodsOpen,
                copy = copy,
                onHomeClick = {
                    methodsOpen = false
                    currentScreen = AppScreen.HOME
                },
                onCenterAClick = {
                    methodsOpen = !methodsOpen
                },
                onSettingsClick = {
                    methodsOpen = false
                    currentScreen = AppScreen.SETTINGS
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding(),
            )

            // Pure-vector splash intro overlay (no profile image)
            if (showSplash) {
                SplashOverlay(
                    draftBadge = copy.draftBadge,
                    onFinished = {
                        showSplash = false
                        onSplashFinished()
                    },
                )
            }
        }
    }
}
