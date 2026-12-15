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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import io.aimobix.vpn.ui.components.glassSurface
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Glassmorphic Aimobix Home screen:
 * - Frosted glass top bar with brand wordmark & active method selector pill.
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
    onRefreshIp: () -> Unit,
    onOpenMethods: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val isConnected = vpnState.phase == ConnectionPhase.CONNECTED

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

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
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
            Column {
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

        // Discreet error banner shown whenever an error message exists (tap to dismiss)
        if (!vpnState.errorMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = vpnState.errorMessage,
                fontSize = 11.sp,
                color = AimobixColors.ErrorRed,
                textAlign = TextAlign.Center,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .glassSurface(
                        shape = RoundedCornerShape(16.dp),
                        topAlpha = 0.12f,
                        bottomAlpha = 0.05f,
                        borderTopAlpha = 0.40f,
                        accentTint = AimobixColors.ErrorRed,
                        tintColor = Color(0xFF2C0909),
                        tintAlpha = 0.64f,
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { io.aimobix.vpn.service.VpnStateBus.setDisconnected() },
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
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
}
