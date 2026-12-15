package io.aimobix.vpn.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Circular/pill-rounded IP tab on the Home screen.
 * - Shows live public IP, country code & latency.
 * - Automatically updates immediately when VPN connects/disconnects.
 * - Tapping refreshes the IP manually with smooth rotation & glow feedback.
 */
@Composable
fun IpStatusPill(
    ipInfo: IpInfo,
    isVpnConnected: Boolean,
    copy: AimobixCopy,
    onRefreshClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMedium),
        label = "ipPillScale",
    )

    val borderColor by animateColorAsState(
        targetValue = when {
            ipInfo.isRefreshing -> AimobixColors.AmberMid.copy(alpha = 0.85f)
            isVpnConnected -> AimobixColors.ConnectedGreen.copy(alpha = 0.55f)
            else -> AimobixColors.BorderSubtle
        },
        animationSpec = tween(380),
        label = "ipBorder",
    )

    val dotColor by animateColorAsState(
        targetValue = when {
            ipInfo.isRefreshing -> AimobixColors.AmberGold
            isVpnConnected -> AimobixColors.ConnectedGreen
            ipInfo.ip.isNotBlank() -> AimobixColors.FlameOrange
            else -> AimobixColors.TextMuted
        },
        animationSpec = tween(350),
        label = "ipDot",
    )

    val infinite = rememberInfiniteTransition(label = "ipSpin")
    val spinDeg by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "spinDeg",
    )

    val shimmerAlpha by infinite.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(650, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "shimmerAlpha",
    )

    Row(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(RoundedCornerShape(percent = 50))
            .background(
                Brush.horizontalGradient(
                    colors = listOf(
                        AimobixColors.CardSurface.copy(alpha = 0.96f),
                        Color(0xFF171722).copy(alpha = 0.96f),
                    )
                )
            )
            .border(
                width = 1.2.dp,
                color = borderColor,
                shape = RoundedCornerShape(percent = 50),
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onRefreshClick()
            }
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        // Leading circular globe badge with live status dot
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(dotColor.copy(alpha = 0.14f))
                .border(1.dp, dotColor.copy(alpha = 0.35f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Public,
                contentDescription = copy.yourIp,
                tint = dotColor,
                modifier = Modifier
                    .size(18.dp)
                    .graphicsLayer { alpha = if (ipInfo.isRefreshing) shimmerAlpha else 1f },
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(horizontalAlignment = Alignment.Start) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = copy.yourIp,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.6.sp,
                    color = AimobixColors.TextMuted,
                )
                if (ipInfo.countryCode.isNotBlank() && !ipInfo.isRefreshing) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = ipInfo.countryCode.uppercase(),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = dotColor,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(dotColor.copy(alpha = 0.15f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
                if (ipInfo.latencyMs > 0L && !ipInfo.isRefreshing) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${ipInfo.latencyMs}ms",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = AimobixColors.TextMuted,
                    )
                }
            }

            AnimatedContent(
                targetState = when {
                    ipInfo.isRefreshing -> copy.checkingIp
                    ipInfo.ip.isNotBlank() -> ipInfo.ip
                    else -> copy.ipUnavailable
                },
                transitionSpec = {
                    (fadeIn(tween(240)) + slideInVertically { it / 2 }) togetherWith
                        (fadeOut(tween(180)) + slideOutVertically { -it / 2 })
                },
                label = "ipTextAnim",
            ) { displayText ->
                Text(
                    text = displayText,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = if (ipInfo.ip.isNotBlank() && !ipInfo.isRefreshing) FontFamily.Monospace else FontFamily.Default,
                    color = if (ipInfo.isRefreshing) AimobixColors.AmberGold else AimobixColors.TextPrimary,
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.05f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = copy.tapToRefreshIp,
                tint = if (ipInfo.isRefreshing) AimobixColors.AmberMid else AimobixColors.TextSecondary,
                modifier = Modifier
                    .size(16.dp)
                    .rotate(if (ipInfo.isRefreshing) spinDeg else 0f),
            )
        }
    }
}
