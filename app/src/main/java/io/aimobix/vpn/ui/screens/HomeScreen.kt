package io.aimobix.vpn.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Flare
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.model.VpnRuntimeState
import io.aimobix.vpn.ui.components.ConnectButton
import io.aimobix.vpn.ui.components.IpStatusPill
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    vpnState: VpnRuntimeState,
    ipInfo: IpInfo,
    activeMethod: VpnMethodDescriptor,
    language: AppLanguage,
    copy: AimobixCopy,
    onConnectToggle: () -> Unit,
    onRefreshIp: () -> Unit,
    onOpenMethods: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isConnected = vpnState.phase == ConnectionPhase.CONNECTED
    var elapsedSec by remember { mutableLongStateOf(0L) }

    LaunchedEffect(vpnState.phase, vpnState.connectedAtEpochMs) {
        val start = vpnState.connectedAtEpochMs
        if (isConnected && start != null) {
            while (true) {
                elapsedSec = ((System.currentTimeMillis() - start) / 1000L).coerceAtLeast(0L)
                delay(1000L)
            }
        } else {
            elapsedSec = 0L
        }
    }

    val statusColor by animateColorAsState(
        targetValue = when (vpnState.phase) {
            ConnectionPhase.CONNECTED -> AimobixColors.ConnectedGreen
            ConnectionPhase.CONNECTING, ConnectionPhase.DISCONNECTING -> AimobixColors.AmberGold
            ConnectionPhase.ERROR -> AimobixColors.ErrorRed
            ConnectionPhase.DISCONNECTED -> AimobixColors.TextSecondary
        },
        animationSpec = tween(350),
        label = "statusColor",
    )

    val statusHeadline = when (vpnState.phase) {
        ConnectionPhase.DISCONNECTED -> copy.statusReady
        ConnectionPhase.CONNECTING -> copy.statusConnecting
        ConnectionPhase.CONNECTED -> copy.statusConnected
        ConnectionPhase.DISCONNECTING -> copy.statusDisconnecting
        ConnectionPhase.ERROR -> copy.statusError
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Minimal top header: Aimobix wordmark + draft badge + active method chip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = copy.appName,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.6.sp,
                    color = AimobixColors.TextPrimary,
                )
                Text(
                    text = copy.draftBadge,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp,
                    color = AimobixColors.AmberMid,
                )
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(percent = 50))
                    .background(AimobixColors.CardSurface)
                    .border(1.dp, AimobixColors.BorderSubtle, RoundedCornerShape(percent = 50))
                    .clickable(onClick = onOpenMethods)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Flare,
                    contentDescription = null,
                    tint = AimobixColors.AmberGold,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (language == AppLanguage.FA) activeMethod.nameFa else activeMethod.nameEn,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AimobixColors.TextPrimary,
                )
            }
        }

        // Circular IP Tab (auto-refreshes immediately on connect/disconnect + tap to refresh)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            IpStatusPill(
                ipInfo = ipInfo,
                isVpnConnected = isConnected,
                copy = copy,
                onRefreshClick = onRefreshIp,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = copy.tapToRefreshIp,
                fontSize = 10.sp,
                color = AimobixColors.TextMuted,
            )
        }

        // Centerpiece exact Aimobix A vector connect button + status readout
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            ConnectButton(
                phase = vpnState.phase,
                onClick = onConnectToggle,
            )

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(modifier = Modifier.width(8.dp))
                AnimatedContent(
                    targetState = statusHeadline,
                    transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(180)) },
                    label = "statusText",
                ) { text ->
                    Text(
                        text = text,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = statusColor,
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            val subline = when {
                isConnected -> buildString {
                    append(formatDuration(elapsedSec))
                    if (vpnState.serverLocation.isNotBlank()) {
                        append("  •  ")
                        append(vpnState.serverLocation)
                    }
                }
                vpnState.phase == ConnectionPhase.ERROR && !vpnState.errorMessage.isNullOrBlank() ->
                    vpnState.errorMessage
                vpnState.statusDetail.isNotBlank() -> vpnState.statusDetail
                else -> copy.tapToConnect
            }

            Text(
                text = subline,
                fontSize = 12.sp,
                fontFamily = if (isConnected) FontFamily.Monospace else FontFamily.Default,
                color = if (vpnState.phase == ConnectionPhase.ERROR) AimobixColors.ErrorRed.copy(alpha = 0.9f) else AimobixColors.TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }

        // Bottom clearance above floating circular dock
        Spacer(modifier = Modifier.height(104.dp))
    }
}

private fun formatDuration(totalSeconds: Long): String {
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) "%02d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
