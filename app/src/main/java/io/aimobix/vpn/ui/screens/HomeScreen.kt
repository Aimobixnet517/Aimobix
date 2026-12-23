package io.aimobix.vpn.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.rememberCoroutineScope
import io.aimobix.vpn.engine.aether.AetherEngine
import io.aimobix.vpn.engine.aether.ExitCountryProbe
import io.aimobix.vpn.model.AetherSettings
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import io.aimobix.vpn.engine.proton.ProtonUiState
import io.aimobix.vpn.engine.tor.TorCountries
import io.aimobix.vpn.mozilla.MozillaEngine
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.model.VpnRuntimeState
import io.aimobix.vpn.service.TelemetrySnapshot
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.components.ConfigsGlassBadge
import io.aimobix.vpn.ui.components.ConnectButton
import io.aimobix.vpn.ui.components.GitHubGlassIcon
import io.aimobix.vpn.ui.components.LiveTelemetryChart
import io.aimobix.vpn.ui.components.TelegramGlassIcon
import io.aimobix.vpn.ui.components.YouTubeGlassIcon
import io.aimobix.vpn.ui.components.glassSurface
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors

private data class IpAddressLine(
    val countryCode: String,
    val countryName: String,
    val address: String,
    val family: String,
)

/**
 * Clean Liquid-Glass Aimobix Home screen:
 *  - Floating Aimobix wordmark + 3D glossy social icons (GitHub, Telegram, YouTube).
 *  - Zero top log/status bar during or after connect (all logs live in Settings -> Log).
 *  - Sculpted 3D optical glass connect medallion + bare public IP readout.
 *  - Directly beneath IP: Configs & Method Settings pills, plus in-app Sign In / Up button
 *    when Proton VPN (or any future WebView-auth method) is selected.
 */
@Composable
fun HomeScreen(
    vpnState: VpnRuntimeState,
    ipInfo: IpInfo,
    ipMethodName: String,
    otherActiveMethodName: String? = null,
    activeMethod: VpnMethodDescriptor,
    /** Aether's exit-country policy ("" = automatic), shown and changed from the home screen. */
    aetherExitCountry: String = "",
    /** Full Aether settings — the country probes test with exactly these (network + flags). */
    aetherSettings: AetherSettings = AetherSettings(),
    onSelectAetherExit: (String) -> Unit = {},
    aetherExitMode: String = "warp",
    onSelectAetherExitMode: (String) -> Unit = {},
    configCount: Int,
    isTestingConfigs: Boolean,
    protonState: ProtonUiState,
    telemetry: TelemetrySnapshot,
    copy: AimobixCopy,
    language: AppLanguage,
    onConnectToggle: () -> Unit,
    onRefreshIp: () -> Unit,
    onOpenConfigs: () -> Unit,
    onOpenMethodSettings: () -> Unit,
    mozillaAccountReady: Boolean = true,
    mozillaAccountCount: Int? = null,
    onOpenMozillaAccounts: () -> Unit = {},
    onOpenProtonAuth: () -> Unit,
    onOpenProtonAccount: () -> Unit,
    onOpenMethods: () -> Unit,
    onGitHubClick: () -> Unit,
    onTelegramClick: () -> Unit,
    onYouTubeClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val isConnected = vpnState.phase == ConnectionPhase.CONNECTED
    val hasError = vpnState.phase == ConnectionPhase.ERROR && !vpnState.errorMessage.isNullOrBlank()

    val pulse = rememberInfiniteTransition(label = "homePulse")
    val pulseAlpha by pulse.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(680, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "homePulseAlpha",
    )

    val ipColor by animateColorAsState(
        targetValue = when {
            ipInfo.isRefreshing -> AimobixColors.AmberGold
            isConnected -> AimobixColors.ConnectedGreen
            else -> AimobixColors.TextPrimary
        },
        animationSpec = tween(280),
        label = "bareIpColor",
    )

    // Dual-stack rows show only addresses actually measured through the current route.
    // Each family keeps its own geolocation; a single-stack fallback never fabricates IPv6.
    val ipRows = remember(ipInfo) {
        buildList {
            if (ipInfo.ipV4.isNotBlank()) {
                add(IpAddressLine(ipInfo.v4CountryCode, ipInfo.v4CountryName, ipInfo.ipV4, "IPv4"))
            }
            if (ipInfo.ipV6.isNotBlank()) {
                add(IpAddressLine(ipInfo.v6CountryCode, ipInfo.v6CountryName, ipInfo.ipV6, "IPv6"))
            }
            if (isEmpty() && ipInfo.ip.isNotBlank()) {
                add(
                    IpAddressLine(
                        countryCode = ipInfo.countryCode,
                        countryName = ipInfo.countryName,
                        address = ipInfo.ip,
                        family = if (ipInfo.ip.contains(':')) "IPv6" else "IPv4",
                    ),
                )
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.height(14.dp))

            // Clean floating top row — NO bar background, NO log card, NO border:
            // VPN name + 3 glossy 3D glass social icons (GitHub, Telegram, YouTube)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = copy.appName,
                    style = TextStyle(
                        fontSize = 26.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.6.sp,
                        brush = Brush.linearGradient(
                            colors = listOf(
                                Color.White,
                                AimobixColors.WordmarkHighlight,
                                AimobixColors.AmberMid,
                            )
                        ),
                    ),
                )

                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GitHubGlassIcon(size = 40.dp, onClick = onGitHubClick)
                        TelegramGlassIcon(size = 40.dp, onClick = onTelegramClick)
                        YouTubeGlassIcon(size = 40.dp, onClick = onYouTubeClick)
                    }
                }
            }

            Spacer(modifier = Modifier.weight(0.28f))

            ConnectButton(
                phase = if (otherActiveMethodName != null) ConnectionPhase.DISCONNECTED else vpnState.phase,
                onClick = onConnectToggle,
            )

            Spacer(modifier = Modifier.height(10.dp))

            if (otherActiveMethodName != null) {
                Text(
                    text = if (language.isRtl) "متصل به $otherActiveMethodName — برای تغییر متود، اتصال را بزنید"
                           else "Connected to $otherActiveMethodName — tap connect to switch",
                    color = AimobixColors.TextSecondary,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                )
            }
            if (otherActiveMethodName == null && vpnState.phase == ConnectionPhase.CONNECTING && vpnState.statusDetail.isNotBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(
                        color = AimobixColors.AmberGold,
                        strokeWidth = 1.8.dp,
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(modifier = Modifier.size(8.dp))
                    AnimatedContent(
                        targetState = vpnState.statusDetail,
                        transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
                        label = "connectProgressDetail",
                    ) { detail ->
                        Text(
                            text = detail,
                            fontSize = 10.5.sp,
                            color = AimobixColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            // Dual-stack public IP readout: 🇩🇪 195.242.214.115  IPv4 • Proton
            //                               🇮🇷 2a02:4540:…       IPv6 • Proton
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onRefreshIp()
                    }
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                if (ipInfo.isRefreshing && ipRows.isEmpty()) {
                    Text(
                        text = "…",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        color = ipColor,
                        textAlign = TextAlign.Center,
                    )
                } else if (ipRows.isEmpty()) {
                    Text(
                        text = "—",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        color = ipColor,
                        textAlign = TextAlign.Center,
                    )
                } else {
                    ipRows.forEach { row ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = io.aimobix.vpn.engine.core.SpeedConfigProfile.countryFlagEmoji(row.countryCode),
                                    fontSize = 14.sp,
                                )
                                Text(
                                    text = row.address,
                                    fontSize = if (row.family == "IPv6") 11.5.sp else 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = FontFamily.Monospace,
                                    letterSpacing = if (row.family == "IPv6") 0.sp else 0.4.sp,
                                    color = ipColor,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val country = row.countryName.ifBlank { row.countryCode }.ifBlank { "Country unavailable" }
                            Text(
                                text = "$country • ${row.family} • $ipMethodName",
                                fontSize = 9.2.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.TextSecondary.copy(alpha = 0.92f),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Proton VPN (or any WebView-auth method) in-app Sign In / Up button
            if (activeMethod.supportsAuthWebView) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .glassSurface(
                            shape = RoundedCornerShape(percent = 50),
                            topAlpha = 0.22f,
                            bottomAlpha = 0.08f,
                            borderTopAlpha = 0.50f,
                            borderBottomAlpha = 0.16f,
                            accentTint = if (protonState.isLoggedIn) AimobixColors.ConnectedGreen else Color(0xFF8B5CF6),
                            borderWidth = 1.05.dp,
                            tintColor = if (protonState.isLoggedIn) Color(0xFF0A241A) else Color(0xFF1C1333),
                            tintAlpha = 0.68f,
                        )
                        .clickable(enabled = !protonState.isSyncing) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (protonState.isLoggedIn) {
                                onOpenProtonAccount()
                            } else {
                                onOpenProtonAuth()
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .graphicsLayer { alpha = if (protonState.isSyncing) pulseAlpha else 1f }
                            .clip(CircleShape)
                            .background(
                                when {
                                    protonState.isSyncing -> AimobixColors.AmberGold
                                    protonState.isLoggedIn -> AimobixColors.ConnectedGreen
                                    else -> Color(0xFFA78BFA)
                                }
                            ),
                    )
                    Text(
                        text = when {
                            protonState.isSyncing -> copy.protonAuthSyncing
                            protonState.isLoggedIn -> copy.protonConnectedAccount
                            else -> copy.protonAuthButton
                        },
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (activeMethod.id == MozillaEngine.ID) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = if (language == AppLanguage.FA) "حساب‌های موزیلا: ${mozillaAccountCount?.toString() ?: "—"}"
                           else "Mozilla accounts: ${mozillaAccountCount?.toString() ?: "—"}",
                    color = AimobixColors.TextPrimary,
                    fontSize = 12.5.sp,
                    modifier = Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.10f))
                        .clickable { onOpenMozillaAccounts() }.padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }

            // Aether's exit lives on the home screen: pick WHICH transport carries it
            // (WARP direct, Psiphon or Tor), then the country. The engine enforces the
            // country through the tunnel on every connect; an unsatisfiable one reverts
            // to Automatic after the connect instead of blocking forever.
            if (activeMethod.id == AetherEngine.ID) {
                Spacer(modifier = Modifier.height(10.dp))
                var exitOpen by remember { mutableStateOf(false) }
                val fa = language == AppLanguage.FA
                val context = LocalContext.current
                val probeScope = rememberCoroutineScope()
                // Absent = never tested, null value = probe running, Pair(ok, ms) = result.
                val countryTests = remember { mutableStateMapOf<String, Pair<Boolean, Long>?>() }
                var testAllRunning by remember { mutableStateOf(false) }
                var testAllDone by remember { mutableStateOf(0) }
                var testAllTotal by remember { mutableStateOf(0) }
                fun runCountryTest(code: String, mainPort: Int, chainPort: Int) {
                    if (testAllRunning) return
                    if (countryTests.containsKey(code) && countryTests[code] == null) return
                    countryTests[code] = null
                    probeScope.launch {
                        val r = ExitCountryProbe.probe(context, aetherSettings, code, mainPort, chainPort)
                        countryTests[code] = (r.outcome == ExitCountryProbe.Outcome.AVAILABLE) to r.ms
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (fa) "روش خروجی" else "Exit transport",
                        fontSize = 10.5.sp,
                        color = AimobixColors.TextSecondary,
                        modifier = Modifier.padding(bottom = 5.dp),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        // WARP is not offered as its own transport chip: the engine runs
                        // warp/wg inside its protocol ladder (user request, 2026-12-23).
                        // Tapping the selected chip returns to that default (value "warp").
                        listOf(
                            "psiphon" to if (fa) "سایفون" else "Psiphon",
                            "tor" to if (fa) "تور" else "Tor",
                        ).forEach { (mode, label) ->
                            val selected = aetherExitMode == mode
                            Text(
                                text = label,
                                fontSize = 11.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) AimobixColors.AmberGold else AimobixColors.TextPrimary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(
                                        if (selected) Color(0xFF3A2E12).copy(alpha = 0.92f)
                                        else Color.White.copy(alpha = 0.10f),
                                    )
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelectAetherExitMode(if (selected) "warp" else mode)
                                    }
                                    .padding(horizontal = 13.dp, vertical = 7.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(7.dp))
                    Text(
                        text = when {
                            aetherExitCountry.isBlank() ->
                                if (fa) "کشور خروجی: خودکار" else "Exit country: Automatic"
                            else ->
                                (if (fa) "کشور خروجی: " else "Exit country: ") +
                                    TorCountries.label(aetherExitCountry, fa)
                        },
                        color = AimobixColors.TextPrimary,
                        fontSize = 12.5.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color.White.copy(alpha = 0.10f))
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                exitOpen = !exitOpen
                            }
                            .padding(horizontal = 16.dp, vertical = 9.dp),
                    )
                    if (exitOpen) {
                        Column(
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .heightIn(max = 216.dp)
                                .verticalScroll(rememberScrollState())
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color(0xFF141826).copy(alpha = 0.92f))
                                .padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            val rows = remember(context) { listOf("" to null) + TorCountries.list(context) }
                            // Test every country on THIS network with the user's own settings;
                            // small batches so the probes do not stampede the radio.
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    text = if (testAllRunning) {
                                        (if (fa) "در حال تست… " else "Testing… ") + testAllDone + "/" + testAllTotal
                                    } else {
                                        if (fa) "🧪 تست همه" else "🧪 Test all"
                                    },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (testAllRunning) AimobixColors.AmberGold else AimobixColors.TextPrimary,
                                    modifier = Modifier
                                        .clickable {
                                            if (!testAllRunning) {
                                                val targets = rows.map { it.first }.filter { it.isNotEmpty() }
                                                if (targets.isNotEmpty()) {
                                                    testAllRunning = true
                                                    testAllDone = 0
                                                    testAllTotal = targets.size
                                                    targets.forEach { countryTests[it] = null }
                                                    probeScope.launch {
                                                        try {
                                                            targets.mapIndexed { i, code -> i to code }
                                                                .chunked(3)
                                                                .forEach { chunk ->
                                                                    coroutineScope {
                                                                        chunk.map { (i, code) ->
                                                                            async {
                                                                                val r = ExitCountryProbe.probe(
                                                                                    context, aetherSettings, code,
                                                                                    1871 + i, 1971 + i,
                                                                                )
                                                                                countryTests[code] =
                                                                                    (r.outcome == ExitCountryProbe.Outcome.AVAILABLE) to r.ms
                                                                            }
                                                                        }.awaitAll()
                                                                    }
                                                                    testAllDone += chunk.size
                                                                }
                                                        } finally {
                                                            testAllRunning = false
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                                if (!testAllRunning && countryTests.isNotEmpty()) {
                                    Text(
                                        text = if (fa) "پاک کردن" else "Clear",
                                        fontSize = 11.sp,
                                        color = AimobixColors.TextSecondary,
                                        modifier = Modifier
                                            .clickable { countryTests.clear() }
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            rows.forEach { (code, _) ->
                                val name = if (code.isEmpty()) {
                                    if (fa) "🌐 خودکار (هر کشوری)" else "🌐 Automatic (any country)"
                                } else {
                                    TorCountries.label(code, fa)
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = (if (aetherExitCountry == code) "●  " else "○  ") + name,
                                        fontSize = 13.sp,
                                        color = AimobixColors.TextPrimary,
                                        modifier = Modifier
                                            .weight(1f)
                                            .clickable {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                onSelectAetherExit(code)
                                                exitOpen = false
                                            }
                                            .padding(start = 18.dp, top = 8.dp, bottom = 8.dp),
                                    )
                                    if (code.isNotEmpty()) {
                                        val st = countryTests[code]
                                        val tested = countryTests.containsKey(code)
                                        val label = when {
                                            !tested -> if (fa) "تست" else "Test"
                                            st == null -> "…"
                                            st.first -> "✓ " + st.second + "ms"
                                            else -> "✗"
                                        }
                                        val tint = when {
                                            !tested -> AimobixColors.TextSecondary
                                            st == null -> AimobixColors.AmberGold
                                            st.first -> AimobixColors.ConnectedGreen
                                            else -> AimobixColors.TextSecondary
                                        }
                                        Text(
                                            text = label,
                                            fontSize = 11.sp,
                                            color = tint,
                                            modifier = Modifier
                                                .padding(end = 14.dp)
                                                .clickable {
                                                    if (!testAllRunning && !(tested && st == null)) {
                                                        runCountryTest(code, 1870, 1970)
                                                    }
                                                }
                                                .padding(horizontal = 8.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Method tabs placed directly beneath the IP / auth button: Configs + Method Settings
            if (activeMethod.supportsConfigs || activeMethod.supportsMethodSettings) {
                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (activeMethod.supportsConfigs && (activeMethod.id != MozillaEngine.ID || mozillaAccountReady)) {
                        Row(
                            modifier = Modifier
                                .glassSurface(
                                    shape = RoundedCornerShape(percent = 50),
                                    topAlpha = 0.20f,
                                    bottomAlpha = 0.06f,
                                    borderTopAlpha = if (isTestingConfigs) 0.56f else 0.36f,
                                    borderBottomAlpha = 0.12f,
                                    accentTint = if (isConnected || configCount > 0) AimobixColors.ConnectedGreen else Color(0xFF60A5FA),
                                    borderWidth = 1.dp,
                                    tintColor = Color(0xFF121626),
                                    tintAlpha = 0.54f,
                                )
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onOpenConfigs()
                                }
                                .padding(horizontal = 13.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            ConfigsGlassBadge(size = 22.dp, isActive = isTestingConfigs || isConnected)
                            Text(
                                text = copy.configsTab,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.TextPrimary,
                            )
                            if (isTestingConfigs) {
                                Box(
                                    modifier = Modifier
                                        .size(6.5.dp)
                                        .graphicsLayer { alpha = pulseAlpha }
                                        .clip(CircleShape)
                                        .background(AimobixColors.AmberGold),
                                )
                            } else if (configCount > 0) {
                                Text(
                                    text = "$configCount",
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isConnected) AimobixColors.ConnectedGreen else Color(0xFF93C5FD),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(percent = 50))
                                        .background(Color.White.copy(alpha = 0.10f))
                                        .padding(horizontal = 6.dp, vertical = 1.5.dp),
                                )
                            }
                        }
                    }

                    if (activeMethod.supportsMethodSettings) {
                        Row(
                            modifier = Modifier
                                .glassSurface(
                                    shape = RoundedCornerShape(percent = 50),
                                    topAlpha = 0.20f,
                                    bottomAlpha = 0.06f,
                                    borderTopAlpha = 0.36f,
                                    borderBottomAlpha = 0.12f,
                                    accentTint = AimobixColors.AmberMid,
                                    borderWidth = 1.dp,
                                    tintColor = Color(0xFF151626),
                                    tintAlpha = 0.54f,
                                )
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onOpenMethodSettings()
                                }
                                .padding(horizontal = 13.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "⚙",
                                fontSize = 13.sp,
                                color = AimobixColors.AmberGold,
                            )
                            Text(
                                text = copy.methodSettingsTab,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.TextPrimary,
                            )
                        }
                    }
                }
            }

            // Minimal dismissible error caption ONLY on hard error (no top log bar!)
            if (hasError) {
                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF2B0A0C).copy(alpha = 0.80f))
                        .border(0.7.dp, AimobixColors.ErrorRed.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = vpnState.errorMessage.orEmpty(),
                        fontSize = 11.sp,
                        color = Color(0xFFFFB4B7),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    Text(
                        text = "×",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.TextSecondary,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.10f))
                            .clickable { VpnStateBus.setDisconnected() }
                            .padding(horizontal = 7.dp, vertical = 1.dp),
                    )
                }
            }

            // Real-time traffic & ping chart (live TrafficStats + real RTT — zero fake values!)
            Spacer(modifier = Modifier.height(14.dp))
            LiveTelemetryChart(
                // Tor's own SOCKS probe measures the VPN; the telemetry sampler
                // must not substitute the app's excluded direct network route.
                snapshot = if (vpnState.activeMethodId == "tor" || vpnState.activeMethodId == "mozilla") telemetry.copy(currentPingMs = vpnState.lastPingMs) else telemetry,
                isConnected = isConnected,
                copy = copy,
            )

            Spacer(modifier = Modifier.weight(0.55f))
            Spacer(modifier = Modifier.height(92.dp))
        }
    }
}
