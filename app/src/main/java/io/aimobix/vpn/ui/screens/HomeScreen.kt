package io.aimobix.vpn.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.zIndex
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.model.VpnRuntimeState
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.components.ConfigsGlassBadge
import io.aimobix.vpn.ui.components.ConnectButton
import io.aimobix.vpn.ui.components.GitHubGlassIcon
import io.aimobix.vpn.ui.components.TelegramGlassIcon
import io.aimobix.vpn.ui.components.YouTubeGlassIcon
import io.aimobix.vpn.ui.components.glassSurface
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Liquid-Glass Aimobix Home screen:
 * - Zero top bar container/border/badge: ONLY the floating VPN name + 3D glossy social icons
 *   (GitHub, Telegram, YouTube) float directly over the living glass backdrop.
 * - Sculpted 3D optical glass connect medallion housing the animated Aimobix "A".
 * - Directly beneath "A": bare public IP readout.
 * - Directly beneath the IP (for Lantern & any future config-capable method): translucent
 *   liquid-glass Configs tab opening the live-testing server sheet.
 * - Expandable floating trace card appears only on connecting/error/tap (zero idle clutter).
 */
@Composable
fun HomeScreen(
    vpnState: VpnRuntimeState,
    ipInfo: IpInfo,
    activeMethod: VpnMethodDescriptor,
    configCount: Int,
    isTestingConfigs: Boolean,
    language: AppLanguage,
    copy: AimobixCopy,
    onConnectToggle: () -> Unit,
    onForceStop: () -> Unit,
    onRefreshIp: () -> Unit,
    onOpenConfigs: () -> Unit,
    onOpenMethodSettings: () -> Unit,
    onGitHubClick: () -> Unit,
    onTelegramClick: () -> Unit,
    onYouTubeClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val isConnected = vpnState.phase == ConnectionPhase.CONNECTED
    val isTransitioning = vpnState.phase == ConnectionPhase.CONNECTING ||
        vpnState.phase == ConnectionPhase.DISCONNECTING
    val hasError = vpnState.phase == ConnectionPhase.ERROR || !vpnState.errorMessage.isNullOrBlank()

    val traceEntries by ConnectTrace.entries.collectAsState()
    val traceLastStep by ConnectTrace.lastStep.collectAsState()
    val traceStartMs by ConnectTrace.attemptStartEpochMs.collectAsState()
    val errorDiagnostics by ConnectTrace.errorDiagnostics.collectAsState()

    var traceExpanded by remember { mutableStateOf(false) }
    var copiedFlash by remember { mutableStateOf(false) }
    var showConnectedToast by remember { mutableStateOf(false) }
    var elapsedMs by remember { mutableLongStateOf(0L) }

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

    LaunchedEffect(vpnState.phase, traceStartMs) {
        if (isTransitioning && traceStartMs > 0L) {
            while (true) {
                elapsedMs = (System.currentTimeMillis() - traceStartMs).coerceAtLeast(0L)
                delay(200L)
            }
        } else if (traceStartMs > 0L) {
            elapsedMs = (System.currentTimeMillis() - traceStartMs).coerceAtLeast(0L)
        } else {
            elapsedMs = 0L
        }
    }

    LaunchedEffect(vpnState.phase) {
        if (vpnState.phase == ConnectionPhase.CONNECTED) {
            showConnectedToast = true
            delay(4_000L)
            if (!traceExpanded) showConnectedToast = false
        } else if (vpnState.phase == ConnectionPhase.DISCONNECTED) {
            showConnectedToast = false
        }
    }

    LaunchedEffect(copiedFlash) {
        if (copiedFlash) {
            delay(1_800L)
            copiedFlash = false
        }
    }

    val showStatusPill = isTransitioning || hasError || showConnectedToast || traceExpanded
    val isNoConfigError = hasError &&
        vpnState.errorMessage.orEmpty().contains("no config to connect with", ignoreCase = true)

    val friendlyErrorHint = if (isNoConfigError) {
        if (language == AppLanguage.FA) {
            "لیست سرورهای لنترن هنوز دریافت نشد."
        } else {
            "Lantern server list could not be fetched yet."
        }
    } else {
        null
    }

    val ipColor by animateColorAsState(
        targetValue = when {
            ipInfo.isRefreshing -> AimobixColors.AmberGold
            isConnected -> AimobixColors.ConnectedGreen
            else -> AimobixColors.TextPrimary
        },
        animationSpec = tween(280),
        label = "bareIpColor",
    )

    val bareIpText = when {
        ipInfo.isRefreshing -> "…"
        ipInfo.ip.isNotBlank() -> ipInfo.ip
        else -> "—"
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

            // Clean floating top row — NO bar background, NO border, NO badge:
            // VPN name only + 3 glossy 3D glass social icons (GitHub, Telegram, YouTube)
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
                                Color(0xFFFFEAB0),
                                AimobixColors.AmberMid,
                            )
                        ),
                    ),
                    modifier = Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        if (traceEntries.isNotEmpty() || hasError) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            traceExpanded = !traceExpanded
                            if (traceExpanded && vpnState.phase == ConnectionPhase.CONNECTED) {
                                showConnectedToast = true
                            }
                        }
                    },
                )

                // Always keep social icons neatly grouped L->R (GitHub, Telegram, YouTube)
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

            Spacer(modifier = Modifier.weight(0.26f))

            ConnectButton(
                phase = vpnState.phase,
                onClick = onConnectToggle,
            )

            Spacer(modifier = Modifier.height(10.dp))

            // Bare public IP readout directly beneath the glass medallion
            AnimatedContent(
                targetState = bareIpText,
                transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(140)) },
                label = "bareIpAnim",
            ) { displayIp ->
                Text(
                    text = displayIp,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.sp,
                    color = ipColor,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onRefreshIp()
                        }
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }

            // Method tabs placed directly beneath the IP: Configs + dedicated Method Settings tab
            if (activeMethod.supportsConfigs || activeMethod.supportsMethodSettings) {
                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (activeMethod.supportsConfigs) {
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

            Spacer(modifier = Modifier.weight(0.74f))
        }

        // Floating liquid-glass live status/trace card (only visible while connecting/connected/error/expanded)
        AnimatedVisibility(
            visible = showStatusPill,
            enter = fadeIn(tween(180)) + slideInVertically(initialOffsetY = { -it / 2 }),
            exit = fadeOut(tween(160)) + slideOutVertically(targetOffsetY = { -it / 2 }),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 66.dp)
                .fillMaxWidth()
                .zIndex(2f),
        ) {
            LiveStatusTraceCard(
                phase = if (hasError) ConnectionPhase.ERROR else vpnState.phase,
                friendlyHint = friendlyErrorHint,
                headline = when {
                    hasError -> vpnState.errorMessage ?: copy.statusError
                    vpnState.phase == ConnectionPhase.DISCONNECTING -> copy.statusDisconnecting
                    vpnState.phase == ConnectionPhase.CONNECTING ->
                        localizeStep(vpnState.statusDetail.ifBlank { traceLastStep.ifBlank { copy.statusConnecting } }, language)
                    vpnState.phase == ConnectionPhase.CONNECTED ->
                        vpnState.serverLocation.ifBlank { copy.statusConnected }
                    else -> traceLastStep.ifBlank { copy.statusReady }
                },
                elapsedText = if (isTransitioning && elapsedMs > 0L) {
                    String.format(Locale.US, "%.1fs", elapsedMs / 1000f)
                } else {
                    ""
                },
                traceEntries = traceEntries,
                errorDiagnostics = errorDiagnostics,
                expanded = traceExpanded,
                copied = copiedFlash,
                canStop = isTransitioning,
                canDismiss = hasError || (!isTransitioning && (showConnectedToast || traceExpanded)),
                copyLabel = copy.copyLabel,
                stopLabel = if (language == AppLanguage.FA) "توقف" else "Stop",
                closeLabel = copy.close,
                onToggleExpand = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    traceExpanded = !traceExpanded
                },
                onCopy = {
                    val report = ConnectTrace.formattedReport(includeLanternLogs = true)
                    val full = buildString {
                        if (!vpnState.errorMessage.isNullOrBlank()) {
                            appendLine("ERROR: ${vpnState.errorMessage}")
                        }
                        append(report)
                    }
                    runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Aimobix Trace", full))
                    }
                    copiedFlash = true
                },
                onStop = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onForceStop()
                },
                onDismiss = {
                    traceExpanded = false
                    showConnectedToast = false
                    if (hasError) {
                        VpnStateBus.setDisconnected()
                    }
                },
            )
        }
    }
}

private fun localizeStep(raw: String, language: AppLanguage): String {
    if (language != AppLanguage.FA) return raw
    return when {
        raw.startsWith("Fetching server list") -> raw
            .replace("Fetching server list (first run)…", "در حال دریافت لیست سرورها (اجرای اول)…")
            .replace("Fetching server list", "در حال دریافت لیست سرورها")
        raw.startsWith("Preparing VPN") -> "آماده‌سازی VPN…"
        raw.startsWith("Waiting for VPN permission") -> "در انتظار تایید مجوز VPN…"
        raw.startsWith("Starting VPN service") -> "راه‌اندازی سرویس VPN…"
        raw.startsWith("Loading Lantern core") -> "بارگذاری هسته لنترن…"
        raw.startsWith("Connecting to Radiance") -> "اتصال به Radiance…"
        raw.startsWith("Starting IPC server") -> "راه‌اندازی IPC…"
        raw.startsWith("Initializing Radiance") -> "مقداردهی Radiance…"
        raw.startsWith("Establishing tunnel") -> "در حال برقراری تونل…"
        raw.startsWith("Verifying tunnel") -> "بررسی وضعیت تونل…"
        else -> raw
    }
}

@Composable
private fun LiveStatusTraceCard(
    phase: ConnectionPhase,
    friendlyHint: String?,
    headline: String,
    elapsedText: String,
    traceEntries: List<String>,
    errorDiagnostics: String,
    expanded: Boolean,
    copied: Boolean,
    canStop: Boolean,
    canDismiss: Boolean,
    copyLabel: String,
    stopLabel: String,
    closeLabel: String,
    onToggleExpand: () -> Unit,
    onCopy: () -> Unit,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isError = phase == ConnectionPhase.ERROR
    val isConnected = phase == ConnectionPhase.CONNECTED
    val isTransitioning = phase == ConnectionPhase.CONNECTING || phase == ConnectionPhase.DISCONNECTING

    val accent = when {
        isError -> AimobixColors.ErrorRed
        isConnected -> AimobixColors.ConnectedGreen
        isTransitioning -> AimobixColors.AmberGold
        else -> AimobixColors.TextSecondary
    }
    val tint = when {
        isError -> Color(0xFF2B0A0C)
        isConnected -> Color(0xFF072318)
        else -> Color(0xFF141522)
    }

    val pulse = rememberInfiniteTransition(label = "traceDot")
    val dotAlpha by pulse.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(650, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "traceDotAlpha",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .glassSurface(
                shape = RoundedCornerShape(20.dp),
                topAlpha = 0.17f,
                bottomAlpha = 0.06f,
                borderTopAlpha = 0.44f,
                borderBottomAlpha = 0.14f,
                accentTint = accent,
                tintColor = tint,
                tintAlpha = 0.84f,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onToggleExpand,
            )
            .padding(horizontal = 13.dp, vertical = 10.dp),
    ) {
        if (!friendlyHint.isNullOrBlank()) {
            Text(
                text = friendlyHint,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFFFFD0D2),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .graphicsLayer { alpha = if (isTransitioning) dotAlpha else 1f }
                    .clip(CircleShape)
                    .background(accent),
            )
            Spacer(modifier = Modifier.width(8.dp))
            if (isError) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Text(
                        text = headline,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFFFFB4B7),
                        textAlign = TextAlign.Start,
                        maxLines = if (expanded) 5 else 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                Text(
                    text = headline,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = AimobixColors.TextPrimary,
                    maxLines = if (expanded) 4 else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            if (elapsedText.isNotEmpty()) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = elapsedText,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                )
            }
            if (canDismiss) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "×",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = AimobixColors.TextSecondary,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.09f))
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 7.dp, vertical = 1.dp),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (expanded) "▲" else "▼",
                fontSize = 9.sp,
                color = AimobixColors.TextSecondary,
            )
        }

        val showLogBox = (expanded && traceEntries.isNotEmpty()) || (isError && errorDiagnostics.isNotBlank())
        AnimatedVisibility(visible = expanded || isError) {
            Column(modifier = Modifier.padding(top = 8.dp)) {
                if (showLogBox) {
                    val scrollState = rememberScrollState()
                    val combinedLog = buildString {
                        if (expanded && traceEntries.isNotEmpty()) {
                            append(traceEntries.joinToString("\n"))
                        }
                        if (errorDiagnostics.isNotBlank()) {
                            if (isNotEmpty()) append("\n--- .lantern/logs ---\n")
                            append(errorDiagnostics)
                        }
                    }
                    LaunchedEffect(combinedLog.length) {
                        scrollState.animateScrollTo(scrollState.maxValue)
                    }
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = combinedLog,
                            fontSize = 9.5.sp,
                            lineHeight = 13.5.sp,
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.Start,
                            color = Color(0xFFD7D7E2),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = if (expanded) 160.dp else 110.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.Black.copy(alpha = 0.48f))
                                .border(0.6.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                                .verticalScroll(scrollState)
                                .padding(8.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TraceMiniAction(
                        label = if (copied) "✓" else copyLabel,
                        accent = AimobixColors.AmberGold,
                        onClick = onCopy,
                    )
                    if (canStop) {
                        TraceMiniAction(
                            label = stopLabel,
                            accent = AimobixColors.ErrorRed,
                            onClick = onStop,
                        )
                    }
                    if (canDismiss) {
                        TraceMiniAction(
                            label = closeLabel,
                            accent = AimobixColors.TextSecondary,
                            onClick = onDismiss,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TraceMiniAction(
    label: String,
    accent: Color,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        color = accent,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(accent.copy(alpha = 0.16f))
            .border(0.7.dp, accent.copy(alpha = 0.36f), RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}
