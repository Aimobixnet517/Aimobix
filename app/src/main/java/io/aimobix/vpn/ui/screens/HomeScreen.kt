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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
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
import io.aimobix.vpn.ui.components.ConnectButton
import io.aimobix.vpn.ui.components.glassSurface
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Glassmorphic Aimobix Home screen:
 * - Frosted glass top bar with brand wordmark & active method selector pill.
 * - Floating top glass live status/trace pill (visible only while connecting, connected briefly,
 *   expanded by tap, or on error — zero clutter when idle).
 * - Automatically shows `.lantern/logs` highlights inside the error card so bootstrap/network
 *   failures can be diagnosed immediately without adb/logcat.
 * - Pure animated letter "A" connect button positioned higher up on screen to leave
 *   generous clean space underneath for future features.
 * - Directly beneath "A": ONLY the bare public IP text (zero icon, zero pill, zero border, zero label).
 */
@Composable
fun HomeScreen(
    vpnState: VpnRuntimeState,
    ipInfo: IpInfo,
    activeMethod: VpnMethodDescriptor,
    language: AppLanguage,
    copy: AimobixCopy,
    onConnectToggle: () -> Unit,
    onForceStop: () -> Unit,
    onRefreshIp: () -> Unit,
    onOpenMethods: () -> Unit,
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
            "لیست سرورهای Lantern هنوز دریافت نشد (اتصال اولیه به سرورهای config)."
        } else {
            "Lantern server list could not be fetched yet (initial bootstrap config)."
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
        // Primary Home layout — button stays anchored even when top trace drawer expands.
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.height(10.dp))

            // Translucent frosted glass header bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassSurface(
                        shape = RoundedCornerShape(22.dp),
                        topAlpha = 0.11f,
                        bottomAlpha = 0.04f,
                        borderTopAlpha = 0.24f,
                        borderBottomAlpha = 0.07f,
                        accentTint = AimobixColors.AmberMid,
                        tintAlpha = 0.44f,
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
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
                ) {
                    Text(
                        text = copy.appName,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.6.sp,
                        color = AimobixColors.TextPrimary,
                    )
                    Text(
                        text = copy.draftBadge,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp,
                        color = AimobixColors.AmberMid,
                    )
                }

                Text(
                    text = if (language == AppLanguage.FA) activeMethod.nameFa else activeMethod.nameEn,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AimobixColors.TextPrimary,
                    modifier = Modifier
                        .glassSurface(
                            shape = RoundedCornerShape(percent = 50),
                            topAlpha = 0.14f,
                            bottomAlpha = 0.06f,
                            borderTopAlpha = 0.28f,
                            borderBottomAlpha = 0.10f,
                            accentTint = AimobixColors.AmberGold,
                            tintAlpha = 0.35f,
                        )
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onOpenMethods,
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }

            // Raised placement: ~28% space above, ~72% open glass space below for future additions
            Spacer(modifier = Modifier.weight(0.28f))

            ConnectButton(
                phase = vpnState.phase,
                onClick = onConnectToggle,
            )

            Spacer(modifier = Modifier.height(14.dp))

            // ONLY bare public IP text directly beneath the letter A
            AnimatedContent(
                targetState = bareIpText,
                transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(140)) },
                label = "bareIpAnim",
            ) { displayIp ->
                Text(
                    text = displayIp,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.8.sp,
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

            // Reserved clean lower glass space for future controls/widgets
            Spacer(modifier = Modifier.weight(0.72f))
        }

        // Floating top live status & step-by-step trace overlay directly beneath the header bar.
        AnimatedVisibility(
            visible = showStatusPill,
            enter = fadeIn(tween(180)) + slideInVertically(initialOffsetY = { -it / 2 }),
            exit = fadeOut(tween(160)) + slideOutVertically(targetOffsetY = { -it / 2 }),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 80.dp)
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
        isError -> Color(0xFF2C0909)
        isConnected -> Color(0xFF072318)
        else -> Color(0xFF19120A)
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
                shape = RoundedCornerShape(18.dp),
                topAlpha = 0.14f,
                bottomAlpha = 0.06f,
                borderTopAlpha = 0.42f,
                borderBottomAlpha = 0.14f,
                accentTint = accent,
                tintColor = tint,
                tintAlpha = 0.86f,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onToggleExpand,
            )
            .padding(horizontal = 12.dp, vertical = 9.dp),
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
                    fontSize = 11.sp,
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
                        .background(Color.White.copy(alpha = 0.08f))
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
                                .border(0.6.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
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
            .background(accent.copy(alpha = 0.14f))
            .border(0.6.dp, accent.copy(alpha = 0.34f), RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}
