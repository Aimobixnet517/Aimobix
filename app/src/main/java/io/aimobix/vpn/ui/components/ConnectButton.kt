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
 * Pure animated typographic letter "A" connect button — NO circle badge, NO raster image.
 * Built for buttery 60fps on low-end phones:
 * - Zero Path/PathMeasure allocations per frame (reused cached buffers).
 * - Animation values are read only inside graphicsLayer / Canvas draw lambdas (0 recompositions/frame).
 * - Instant radial tap shockwave ring guarantees unmistakable touch feedback on every tap.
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

    // Immediate expanding feedback ring triggered directly on click (works even if OS/service is slow).
    val tapPulse = remember { Animatable(1f) }

    val pressScale = animateFloatAsState(
        targetValue = when {
            pressed -> 0.88f
            isConnected -> 1.05f
            isConnecting -> 0.97f
            else -> 1f
        },
        animationSpec = spring(dampingRatio = 0.50f, stiffness = Spring.StiffnessMediumLow),
        label = "aPressScale",
    )

    val connectedBlend = animateFloatAsState(
        targetValue = if (isConnected) 1f else 0f,
        animationSpec = tween(480, easing = FastOutSlowInEasing),
        label = "aConnectedBlend",
    )

    val infinite = rememberInfiniteTransition(label = "aLetterAnim")
    val sheen = infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isConnecting) 1050 else 3400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "aSheen",
    )
    val breath = infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isConnecting) 750 else if (isConnected) 1900 else 3000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "aBreath",
    )

    // Pre-allocate PathMeasure & trace buffers ONCE so draw frames allocate zero memory.
    val outerMeasure = remember {
        PathMeasure().apply { setPath(AimobixLogoVector.unitOuterPath, true) }
    }
    val innerMeasure = remember {
        PathMeasure().apply { setPath(AimobixLogoVector.unitInnerPath, true) }
    }
    val traceSegment = remember { Path() }
    val innerTraceSegment = remember { Path() }
    val idleFill = remember {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to Color(0xFFFFE07A),
                0.36f to AimobixColors.AmberMid,
                0.72f to AimobixColors.FlameOrange,
                1.00f to AimobixColors.EmberRed,
            ),
            start = Offset(22f, 10f),
            end = Offset(82f, 92f),
        )
    }

    Box(
        modifier = modifier
            .size(196.dp)
            .graphicsLayer {
                val b = breath.value
                val lift = if (isConnected) -5f - b * 4f else -b * 3f
                val pulse = if (isConnecting) 0.045f * b else 0.018f * b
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
                    tapPulse.animateTo(1f, animationSpec = tween(520, easing = FastOutSlowInEasing))
                }
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(196.dp)) {
            val minDim = size.minDimension
            val scale = minDim / 100f
            val offsetX = (size.width - minDim) / 2f
            val offsetY = (size.height - minDim) / 2f
            val b = breath.value
            val s = sheen.value
            val cb = connectedBlend.value
            val tp = tapPulse.value

            val accentGlow = when {
                isConnected -> AimobixColors.ConnectedGreen
                isError -> AimobixColors.ErrorRed
                isConnecting -> AimobixColors.AmberGold
                else -> AimobixColors.FlameOrange
            }

            // Soft feathered ambient aura floating directly behind the letter A (NO static ring/badge border)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        accentGlow.copy(
                            alpha = when {
                                isConnecting -> 0.34f + b * 0.18f
                                isConnected -> 0.24f + b * 0.10f
                                else -> 0.18f + b * 0.09f
                            }
                        ),
                        AimobixColors.AmberMid.copy(alpha = (if (isConnecting) 0.11f else 0.04f) + b * 0.04f),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = minDim * 0.49f,
                ),
                radius = minDim * 0.49f,
                center = center,
            )

            // Instant transient shockwave ring on every tap (fades to 0 immediately after 520ms)
            if (tp < 0.99f) {
                drawCircle(
                    color = AimobixColors.AmberGold.copy(alpha = (1f - tp) * 0.65f),
                    radius = minDim * (0.18f + tp * 0.32f),
                    center = center,
                    style = Stroke(width = (3.6f * (1f - tp * 0.6f)).dp.toPx()),
                )
            }

            // Crisp rotating energy arc while actively connecting or disconnecting
            if (isConnecting) {
                val arcSize = minDim * 0.88f
                val topLeft = Offset((size.width - arcSize) / 2f, (size.height - arcSize) / 2f)
                drawArc(
                    color = AimobixColors.AmberGold.copy(alpha = 0.78f),
                    startAngle = s * 360f,
                    sweepAngle = 78f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = Size(arcSize, arcSize),
                    style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round),
                )
                drawArc(
                    color = AimobixColors.FlameOrange.copy(alpha = 0.42f),
                    startAngle = s * 360f + 180f,
                    sweepAngle = 52f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = Size(arcSize, arcSize),
                    style = Stroke(width = 2.0.dp.toPx(), cap = StrokeCap.Round),
                )
            }

            withTransform({
                translate(left = offsetX, top = offsetY)
                scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
            }) {
                // Luminous translucent halo hugging ONLY the letter A contour
                drawPath(
                    path = AimobixLogoVector.unitFullPath,
                    color = accentGlow.copy(alpha = 0.12f + b * 0.10f),
                    style = Stroke(width = 7.5f, join = StrokeJoin.Round),
                )

                // Pure animated letter A body
                drawPath(
                    path = AimobixLogoVector.unitFullPath,
                    brush = idleFill,
                    alpha = if (isError) 0.72f else 0.94f,
                )

                // Subtle emerald luminescence when connected
                if (cb > 0.02f) {
                    drawPath(
                        path = AimobixLogoVector.unitFullPath,
                        color = AimobixColors.ConnectedGreen.copy(alpha = 0.28f * cb),
                    )
                }

                // Liquid diagonal shimmer sweeping smoothly across the letter A
                val sweepStart = -55f + s * 195f
                drawPath(
                    path = AimobixLogoVector.unitFullPath,
                    brush = Brush.linearGradient(
                        colorStops = arrayOf(
                            0.0f to Color.Transparent,
                            0.42f to Color.White.copy(alpha = if (isConnecting) 0.62f else 0.36f),
                            0.55f to AimobixColors.AmberGold.copy(alpha = 0.24f),
                            1.0f to Color.Transparent,
                        ),
                        start = Offset(sweepStart, 8f),
                        end = Offset(sweepStart + 42f, 92f),
                    ),
                )

                // Fine frosted specular outline defining the crisp geometric letter A
                drawPath(
                    path = AimobixLogoVector.unitFullPath,
                    color = Color.White.copy(alpha = if (isConnected) 0.46f else 0.32f),
                    style = Stroke(width = 1.15f, join = StrokeJoin.Round),
                )

                // Animated luminous energy spark racing along the A's outer contour
                val totalLen = outerMeasure.length
                val segLen = if (isConnecting) totalLen * 0.28f else totalLen * 0.14f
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
                    color = if (isConnected) Color(0xFFB8FFE0) else Color(0xFFFFF4C2),
                    alpha = if (isConnecting) 0.96f else 0.72f,
                    style = Stroke(
                        width = if (isConnecting) 2.7f else 1.7f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )

                // Counter-moving inner counter triangle pulse while connecting
                if (isConnecting || isConnected) {
                    val iTotal = innerMeasure.length
                    val iStart = (1f - s) * iTotal
                    val iLen = iTotal * (if (isConnecting) 0.40f else 0.22f)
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
                        alpha = if (isConnecting) 0.90f else 0.45f,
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
