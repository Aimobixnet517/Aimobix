package io.aimobix.vpn.ui.components

import androidx.compose.animation.core.Animatable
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.launch

/**
 * Liquid-Glass 3D optical connect medallion housing the iconic geometric Aimobix "A":
 * - Translucent frosted circular glass lens with curved top specular reflection dome,
 *   bottom bounced caustic arc, dual-tone metallic-glass bevel rim, and rotating glint.
 * - Floating luminous letter "A" with sweeping liquid shimmer and contour energy spark.
 * - Double expanding tap shockwaves + spring press compression for silky 60-120fps feedback.
 * - Zero Path/PathMeasure allocations per frame.
 */
@Composable
fun ConnectButton(
    phase: ConnectionPhase,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    val isConnecting = phase == ConnectionPhase.CONNECTING || phase == ConnectionPhase.DISCONNECTING
    val isConnected = phase == ConnectionPhase.CONNECTED
    val isError = phase == ConnectionPhase.ERROR

    val tapPulse = remember { Animatable(1f) }
    val tapPulseDelayed = remember { Animatable(1f) }

    val pressScale = animateFloatAsState(
        targetValue = when {
            pressed -> 0.89f
            isConnected -> 1.05f
            isConnecting -> 0.98f
            else -> 1f
        },
        animationSpec = spring(dampingRatio = 0.46f, stiffness = Spring.StiffnessMediumLow),
        label = "aGlassPressScale",
    )

    val connectedBlend = animateFloatAsState(
        targetValue = if (isConnected) 1f else 0f,
        animationSpec = tween(520, easing = FastOutSlowInEasing),
        label = "aConnectedBlend",
    )

    val infinite = rememberInfiniteTransition(label = "aLiquidGlassAnim")
    val sheen = infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isConnecting) 1000 else 3600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "aSheen",
    )
    val breath = infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isConnecting) 760 else if (isConnected) 2100 else 3200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "aBreath",
    )

    val outerMeasure = remember {
        PathMeasure().apply { setPath(AimobixLogoVector.unitOuterPath, true) }
    }
    val innerMeasure = remember {
        PathMeasure().apply { setPath(AimobixLogoVector.unitInnerPath, true) }
    }
    val traceSegment = remember { Path() }
    val innerTraceSegment = remember { Path() }
    val activePalette = AimobixColors.ActivePalette
    val idleFill = remember(activePalette) {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to AimobixColors.WordmarkHighlight,
                0.35f to AimobixColors.AmberMid,
                0.72f to AimobixColors.FlameOrange,
                1.00f to AimobixColors.EmberRed,
            ),
            start = Offset(22f, 10f),
            end = Offset(82f, 92f),
        )
    }

    Box(
        modifier = modifier
            .size(218.dp)
            .graphicsLayer {
                val b = breath.value
                val lift = if (isConnected) -5f - b * 4f else -b * 3f
                val pulse = if (isConnecting) 0.036f * b else 0.015f * b
                scaleX = pressScale.value + pulse
                scaleY = pressScale.value + pulse
                translationY = lift
            }
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClickLabel = "Toggle VPN",
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                scope.launch {
                    tapPulse.snapTo(0f)
                    tapPulse.animateTo(1f, animationSpec = tween(560, easing = FastOutSlowInEasing))
                }
                scope.launch {
                    tapPulseDelayed.snapTo(0f)
                    tapPulseDelayed.animateTo(1f, animationSpec = tween(820, easing = FastOutSlowInEasing))
                }
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(218.dp)) {
            val minDim = size.minDimension
            val b = breath.value
            val s = sheen.value
            val cb = connectedBlend.value
            val tp1 = tapPulse.value
            val tp2 = tapPulseDelayed.value
            val lensRadius = minDim * 0.375f

            val accentGlow = when {
                isConnected -> AimobixColors.ConnectedGreen
                isError -> AimobixColors.ErrorRed
                isConnecting -> AimobixColors.AmberGold
                else -> AimobixColors.FlameOrange
            }

            // 1. Deep soft ambient caustic aura behind the 3D glass sphere
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        accentGlow.copy(
                            alpha = when {
                                isConnecting -> 0.40f + b * 0.16f
                                isConnected -> 0.30f + b * 0.12f
                                else -> 0.24f + b * 0.10f
                            }
                        ),
                        (if (isConnected) Color(0xFF38BDF8) else AimobixColors.AmberMid)
                            .copy(alpha = 0.09f + b * 0.05f),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = minDim * 0.50f,
                ),
                radius = minDim * 0.50f,
                center = center,
            )

            // 2. Double expanding liquid ripple shockwaves on every tap
            if (tp1 < 0.99f) {
                drawCircle(
                    color = accentGlow.copy(alpha = (1f - tp1) * 0.62f),
                    radius = lensRadius * (0.95f + tp1 * 0.38f),
                    center = center,
                    style = Stroke(width = (3.4f * (1f - tp1 * 0.6f)).dp.toPx()),
                )
            }
            if (tp2 < 0.99f) {
                drawCircle(
                    color = Color.White.copy(alpha = (1f - tp2) * 0.34f),
                    radius = lensRadius * (0.86f + tp2 * 0.50f),
                    center = center,
                    style = Stroke(width = (1.8f * (1f - tp2 * 0.5f)).dp.toPx()),
                )
            }

            // 3. Soft translucent outer liquid-glass halo ring framing the sphere
            drawCircle(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.22f),
                        accentGlow.copy(alpha = 0.16f),
                        Color.White.copy(alpha = 0.06f),
                    ),
                    start = Offset(center.x - lensRadius, center.y - lensRadius),
                    end = Offset(center.x + lensRadius, center.y + lensRadius),
                ),
                radius = lensRadius * 1.12f,
                center = center,
                style = Stroke(width = 1.dp.toPx()),
            )

            // 4. Sculpted 3D optical glass sphere body (smoky translucent dome)
            drawCircle(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.00f to Color.White.copy(alpha = if (pressed) 0.22f else 0.16f),
                        0.42f to accentGlow.copy(alpha = if (isConnected) 0.16f else 0.12f),
                        0.76f to Color(0xFF141626).copy(alpha = 0.52f),
                        1.00f to Color(0xFF0A0C16).copy(alpha = 0.68f),
                    ),
                    center = Offset(center.x - lensRadius * 0.26f, center.y - lensRadius * 0.32f),
                    radius = lensRadius * 1.38f,
                ),
                radius = lensRadius,
                center = center,
            )

            // 5. Overhead liquid glass specular dome reflection crescent
            drawOval(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.38f),
                        Color.White.copy(alpha = 0.08f),
                        Color.Transparent,
                    ),
                    startY = center.y - lensRadius * 0.90f,
                    endY = center.y - lensRadius * 0.08f,
                ),
                topLeft = Offset(center.x - lensRadius * 0.66f, center.y - lensRadius * 0.88f),
                size = Size(lensRadius * 1.32f, lensRadius * 0.72f),
            )

            // 6. Bottom internal caustic bounce light inside the glass sphere
            drawArc(
                color = accentGlow.copy(alpha = 0.42f + b * 0.16f),
                startAngle = 24f,
                sweepAngle = 132f,
                useCenter = false,
                topLeft = Offset(center.x - lensRadius * 0.84f, center.y - lensRadius * 0.84f),
                size = Size(lensRadius * 1.68f, lensRadius * 1.68f),
                style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round),
            )

            // 7. Razor-sharp dual-tone 3D glass bezel rim
            drawCircle(
                brush = Brush.linearGradient(
                    colorStops = arrayOf(
                        0.00f to Color.White.copy(alpha = 0.72f),
                        0.32f to accentGlow.copy(alpha = 0.48f),
                        0.66f to Color.White.copy(alpha = 0.16f),
                        1.00f to (if (isConnected) Color(0xFF6EE7B7) else Color(0xFF9AC5FF)).copy(alpha = 0.56f),
                    ),
                    start = Offset(center.x - lensRadius, center.y - lensRadius),
                    end = Offset(center.x + lensRadius, center.y + lensRadius),
                ),
                radius = lensRadius,
                center = center,
                style = Stroke(width = 1.6.dp.toPx()),
            )

            // 8. Smooth rotating glass rim catchlight / connecting comet arcs
            val arcRadius = if (isConnecting) lensRadius * 1.12f else lensRadius
            val arcSize = arcRadius * 2f
            val arcTopLeft = Offset(center.x - arcRadius, center.y - arcRadius)
            drawArc(
                color = if (isConnecting) AimobixColors.AmberGold.copy(alpha = 0.90f)
                else Color.White.copy(alpha = if (isConnected) 0.58f else 0.36f),
                startAngle = s * 360f,
                sweepAngle = if (isConnecting) 84f else 42f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = Size(arcSize, arcSize),
                style = Stroke(width = (if (isConnecting) 3.0f else 1.8f).dp.toPx(), cap = StrokeCap.Round),
            )
            if (isConnecting) {
                drawArc(
                    color = AimobixColors.FlameOrange.copy(alpha = 0.55f),
                    startAngle = s * 360f + 180f,
                    sweepAngle = 58f,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = Size(arcSize, arcSize),
                    style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
                )
            }

            // 9. Iconic geometric Aimobix "A" floating inside the optical glass sphere
            val glyphBox = minDim * 0.44f
            val scale = glyphBox / 100f
            val offsetX = (size.width - glyphBox) / 2f
            val offsetY = (size.height - glyphBox) / 2f - minDim * 0.008f

            withTransform({
                translate(left = offsetX, top = offsetY)
                scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
            }) {
                // Soft inner floating shadow for 3D parallax elevation inside the glass
                withTransform({ translate(top = 3.2f) }) {
                    drawPath(
                        path = AimobixLogoVector.unitFullPath,
                        color = Color.Black.copy(alpha = 0.34f),
                    )
                }

                // Luminous translucent halo hugging ONLY the letter A contour
                drawPath(
                    path = AimobixLogoVector.unitFullPath,
                    color = accentGlow.copy(alpha = 0.22f + b * 0.14f),
                    style = Stroke(width = 7.5f, join = StrokeJoin.Round),
                )

                // Pure animated letter A body
                drawPath(
                    path = AimobixLogoVector.unitFullPath,
                    brush = idleFill,
                    alpha = if (isError) 0.72f else 0.96f,
                )

                // Emerald glass infusion when connected
                if (cb > 0.02f) {
                    drawPath(
                        path = AimobixLogoVector.unitFullPath,
                        color = AimobixColors.ConnectedGreen.copy(alpha = 0.34f * cb),
                    )
                }

                // Diagonal liquid shimmer gliding across the A
                val sweepStart = -55f + s * 195f
                drawPath(
                    path = AimobixLogoVector.unitFullPath,
                    brush = Brush.linearGradient(
                        colorStops = arrayOf(
                            0.0f to Color.Transparent,
                            0.42f to Color.White.copy(alpha = if (isConnecting) 0.68f else 0.42f),
                            0.55f to AimobixColors.AmberGold.copy(alpha = 0.28f),
                            1.0f to Color.Transparent,
                        ),
                        start = Offset(sweepStart, 8f),
                        end = Offset(sweepStart + 42f, 92f),
                    ),
                )

                // Fine frosted specular outline defining the crisp geometric letter A
                drawPath(
                    path = AimobixLogoVector.unitFullPath,
                    color = Color.White.copy(alpha = if (isConnected) 0.56f else 0.38f),
                    style = Stroke(width = 1.25f, join = StrokeJoin.Round),
                )

                // Racing luminous spark along the outer A contour
                val totalLen = outerMeasure.length
                val segLen = if (isConnecting) totalLen * 0.30f else totalLen * 0.15f
                val startD = s * totalLen
                val endD = startD + segLen
                traceSegment.reset()
                if (endD <= totalLen) {
                    outerMeasure.getSegment(startD, endD, traceSegment, true)
                } else {
                    outerMeasure.getSegment(startD, totalLen, traceSegment, true)
                    outerMeasure.getSegment(0f, endD - totalLen, traceSegment, true)
                }
                drawPath(
                    path = traceSegment,
                    color = if (isConnected) Color(0xFFD6FFEB) else Color(0xFFFFF8D6),
                    alpha = if (isConnecting) 0.96f else 0.78f,
                    style = Stroke(
                        width = if (isConnecting) 2.8f else 1.8f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )

                // Counter-moving inner triangle pulse while connecting / connected
                if (isConnecting || isConnected) {
                    val iTotal = innerMeasure.length
                    val iStart = (1f - s) * iTotal
                    val iLen = iTotal * (if (isConnecting) 0.42f else 0.24f)
                    val iEnd = iStart + iLen
                    innerTraceSegment.reset()
                    if (iEnd <= iTotal) {
                        innerMeasure.getSegment(iStart, iEnd, innerTraceSegment, true)
                    } else {
                        innerMeasure.getSegment(iStart, iTotal, innerTraceSegment, true)
                        innerMeasure.getSegment(0f, iEnd - iTotal, innerTraceSegment, true)
                    }
                    drawPath(
                        path = innerTraceSegment,
                        color = accentGlow,
                        alpha = if (isConnecting) 0.92f else 0.50f,
                        style = Stroke(
                            width = 2.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        ),
                    )
                }
            }
        }
    }
}
