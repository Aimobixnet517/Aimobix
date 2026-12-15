package io.aimobix.vpn.ui.components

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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.ui.components.AimobixLogoVector.drawAimobixMark
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Hero VPN Connect Button shaped EXACTLY like the Aimobix orange/amber vector "A".
 * Pure vector geometry with rich multi-layered animations for every connection phase.
 */
@Composable
fun ConnectButton(
    phase: ConnectionPhase,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    val isConnecting = phase == ConnectionPhase.CONNECTING || phase == ConnectionPhase.DISCONNECTING
    val isConnected = phase == ConnectionPhase.CONNECTED
    val isError = phase == ConnectionPhase.ERROR

    val targetScale = when {
        pressed -> 0.91f
        isConnected -> 1.04f
        isConnecting -> 0.98f
        else -> 1f
    }
    val springScale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = spring(dampingRatio = 0.50f, stiffness = Spring.StiffnessMediumLow),
        label = "connectSpringScale",
    )

    val connectedBlend by animateFloatAsState(
        targetValue = if (isConnected) 1f else 0f,
        animationSpec = tween(550, easing = FastOutSlowInEasing),
        label = "connectedBlend",
    )

    val infinite = rememberInfiniteTransition(label = "connectMotion")
    val breath by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isConnected) 1800 else 2800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breath",
    )
    val orbitDeg by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isConnecting) 1250 else 5800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "orbitDeg",
    )
    val pulseWave by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isConnecting) 1100 else 2400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulseWave",
    )

    Box(
        modifier = modifier
            .size(260.dp)
            .graphicsLayer {
                val breathBonus = if (isConnecting) 0.02f * breath else 0.015f * breath
                scaleX = springScale + breathBonus
                scaleY = springScale + breathBonus
            }
            .clickable(
                interactionSource = interaction,
                indication = null,
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(260.dp)) {
            val w = size.width
            val h = size.height
            val center = Offset(w / 2f, h / 2f)
            val baseRadius = size.minDimension * 0.42f

            // Ambient radial backdrop aura
            val auraColor = when {
                isConnected -> AimobixColors.ConnectedGreen
                isError -> AimobixColors.ErrorRed
                else -> AimobixColors.FlameOrange
            }
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        auraColor.copy(alpha = (if (isConnected) 0.34f else 0.22f) + breath * 0.12f),
                        AimobixColors.FlameOrange.copy(alpha = 0.06f + breath * 0.05f),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = size.minDimension * 0.50f,
                ),
                radius = size.minDimension * 0.50f,
                center = center,
            )

            // Expanding pulse waves while connecting or connected
            if (isConnecting || isConnected) {
                listOf(0f, 0.5f).forEach { shift ->
                    val t = (pulseWave + shift) % 1f
                    drawCircle(
                        color = auraColor.copy(alpha = (1f - t) * (if (isConnecting) 0.52f else 0.28f)),
                        radius = baseRadius * (0.86f + t * 0.32f),
                        center = center,
                        style = Stroke(width = (2.6f - t * 1.6f).dp.toPx()),
                    )
                }
            }

            // Minimal orbital hairline ring
            drawCircle(
                color = Color.White.copy(alpha = if (isConnected) 0.10f else 0.06f),
                radius = baseRadius,
                center = center,
                style = Stroke(width = 1.dp.toPx()),
            )

            // Dynamic energy arcs
            val arcRadius = baseRadius
            val arcTopLeft = Offset(center.x - arcRadius, center.y - arcRadius)
            val arcSize = Size(arcRadius * 2f, arcRadius * 2f)
            val arcSweep = when {
                isConnecting -> 115f
                isConnected -> 220f
                else -> 68f
            }
            drawArc(
                brush = Brush.sweepGradient(
                    colorStops = if (isConnected) {
                        arrayOf(
                            0.0f to Color.Transparent,
                            0.5f to AimobixColors.ConnectedGreen,
                            0.85f to AimobixColors.AmberGold,
                            1.0f to Color.Transparent,
                        )
                    } else {
                        arrayOf(
                            0.0f to Color.Transparent,
                            0.45f to AimobixColors.EmberRed,
                            0.82f to AimobixColors.AmberGold,
                            1.0f to Color.Transparent,
                        )
                    },
                    center = center,
                ),
                startAngle = orbitDeg,
                sweepAngle = arcSweep,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(
                    width = (if (isConnecting) 3.5f else 2.2f).dp.toPx(),
                    cap = StrokeCap.Round,
                ),
            )

            if (isConnecting) {
                drawArc(
                    color = AimobixColors.AmberGold.copy(alpha = 0.65f),
                    startAngle = -orbitDeg * 1.35f,
                    sweepAngle = 62f,
                    useCenter = false,
                    topLeft = Offset(arcTopLeft.x + 12f, arcTopLeft.y + 12f),
                    size = Size(arcSize.width - 24f, arcSize.height - 24f),
                    style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round),
                )
            }

            // Hero exact Aimobix "A" vector button centered inside the energy ring
            val logoScaleRatio = 0.64f
            val insetX = size.width * (1f - logoScaleRatio) / 2f
            val insetY = size.height * (1f - logoScaleRatio) / 2f + 2.dp.toPx()
            withTransform({
                translate(left = insetX, top = insetY)
                scale(scaleX = logoScaleRatio, scaleY = logoScaleRatio, pivot = Offset.Zero)
            }) {
                drawAimobixMark(
                    fillAlpha = if (isError) 0.72f else 1f,
                    glowIntensity = when {
                        isConnected -> 1.15f + breath * 0.35f
                        isConnecting -> 0.85f + breath * 0.45f
                        else -> 0.55f + breath * 0.25f
                    },
                    connectedBlend = connectedBlend,
                    drawRim = true,
                )
            }
        }
    }
}
