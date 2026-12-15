package io.aimobix.vpn.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.model.VpnRuntimeState
import io.aimobix.vpn.ui.components.ConnectButton
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Minimal Aimobix Home screen:
 * - Animated pure-vector "A" connect button dead-center.
 * - Directly beneath it: ONLY the bare public IP text (no icon, no pill, no shape, no label).
 *   Tapping the IP refreshes it immediately; VPN connect/disconnect also refreshes it automatically.
 */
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
    val haptic = LocalHapticFeedback.current
    val isConnected = vpnState.phase == ConnectionPhase.CONNECTED
    val isError = vpnState.phase == ConnectionPhase.ERROR

    val ipColor by animateColorAsState(
        targetValue = when {
            ipInfo.isRefreshing -> AimobixColors.AmberGold
            isConnected -> AimobixColors.ConnectedGreen
            else -> AimobixColors.TextPrimary
        },
        animationSpec = tween(320),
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
            .padding(horizontal = 24.dp),
    ) {
        // Minimal top header: Aimobix wordmark + active method label
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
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

            Text(
                text = if (language == AppLanguage.FA) activeMethod.nameFa else activeMethod.nameEn,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = AimobixColors.TextSecondary,
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onOpenMethods,
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }

        // Surface real connection errors discreetly above the center button (never crashes app).
        if (isError && !vpnState.errorMessage.isNullOrBlank()) {
            Text(
                text = vpnState.errorMessage,
                fontSize = 11.sp,
                color = AimobixColors.ErrorRed.copy(alpha = 0.92f),
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 74.dp, start = 8.dp, end = 8.dp),
            )
        }

        // Dead-center connect button + ONLY bare IP text directly underneath
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            ConnectButton(
                phase = vpnState.phase,
                onClick = onConnectToggle,
            )

            Spacer(modifier = Modifier.height(18.dp))

            AnimatedContent(
                targetState = bareIpText,
                transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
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
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}
