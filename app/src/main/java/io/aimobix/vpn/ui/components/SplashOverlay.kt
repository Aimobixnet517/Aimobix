package io.aimobix.vpn.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.ui.components.AimobixLogoVector.drawAimobixMark
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pure-vector splash intro optimized for low-end devices:
 * - Zero Path / PathMeasure / Brush allocations per frame.
 * - Absorbs all taps so nothing underneath triggers during launch; tapping skips immediately.
 */
@Composable
fun SplashOverlay(
    draftBadge: String,
    onFinished: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val drawProgress = remember { Animatable(0f) }
    val fillAlpha = remember { Animatable(0f) }
    val logoScale = remember { Animatable(0.80f) }
    val waveProgress = remember { Animatable(0f) }
    val textAlpha = remember { Animatable(0f) }
    val exitAlpha = remember { Animatable(1f) }
    var isExiting by remember { mutableStateOf(false) }

    // Precomputed once for zero GC pressure during launch animation
    val outerMeasure = remember {
        PathMeasure().apply { setPath(AimobixLogoVector.unitOuterPath, true) }
    }
    val innerMeasure = remember {
        PathMeasure().apply { setPath(AimobixLogoVector.unitInnerPath, true) }
    }
    val segOuter = remember { Path() }
    val segInner = remember { Path() }
    val backdropBrush = remember {
        Brush.radialGradient(
            colors = listOf(
                Color(0xFF1F0C02),
                AimobixColors.Obsidian,
                Color(0xFF000000),
            )
        )
    }

    fun finishGracefully(fast: Boolean) {
        if (isExiting) return
        isExiting = true
        scope.launch {
            runCatching {
                exitAlpha.animateTo(
                    0f,
                    animationSpec = tween(if (fast) 150 else 320, easing = FastOutSlowInEasing),
                )
            }
            onFinished()
        }
    }

    LaunchedEffect(Unit) {
        try {
            launch {
                waveProgress.animateTo(1f, animationSpec = tween(1250, easing = LinearOutSlowInEasing))
            }
            drawProgress.animateTo(1f, animationSpec = tween(680, easing = FastOutSlowInEasing))
            launch {
                fillAlpha.animateTo(1f, animationSpec = tween(380, easing = FastOutSlowInEasing))
            }
            launch {
                logoScale.animateTo(
                    1f,
                    animationSpec = spring(dampingRatio = 0.58f, stiffness = Spring.StiffnessMediumLow),
                )
            }
            delay(160)
            textAlpha.animateTo(1f, animationSpec = tween(340, easing = FastOutSlowInEasing))
            delay(420)
            finishGracefully(fast = false)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            finishGracefully(fast = true)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = exitAlpha.value }
            .background(backdropBrush)
            .pointerInput(Unit) {
                detectTapGestures { finishGracefully(fast = true) }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Canvas(
                modifier = Modifier
                    .size(178.dp)
                    .graphicsLayer {
                        val s = logoScale.value + (1f - exitAlpha.value) * 0.12f
                        scaleX = s
                        scaleY = s
                    }
            ) {
                val minDim = size.minDimension
                val scale = minDim / 100f
                val wp = waveProgress.value

                if (wp > 0.01f && wp < 0.99f) {
                    drawCircle(
                        color = AimobixColors.FlameOrange.copy(alpha = (1f - wp) * 0.30f),
                        radius = (minDim * 0.24f) + wp * minDim * 0.52f,
                        center = center,
                        style = Stroke(width = 2.dp.toPx() * (1f - wp * 0.5f)),
                    )
                }

                val strokeFade = (1f - fillAlpha.value * 0.72f).coerceIn(0f, 1f)
                if (strokeFade > 0.02f) {
                    segOuter.reset()
                    segInner.reset()
                    outerMeasure.getSegment(0f, outerMeasure.length * drawProgress.value, segOuter, true)
                    innerMeasure.getSegment(0f, innerMeasure.length * drawProgress.value, segInner, true)
                    withTransform({
                        translate(
                            left = (size.width - minDim) / 2f,
                            top = (size.height - minDim) / 2f,
                        )
                        scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
                    }) {
                        drawPath(
                            path = segOuter,
                            brush = AimobixLogoVector.unitBaseBrush,
                            alpha = strokeFade,
                            style = Stroke(width = 2.5f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                        drawPath(
                            path = segInner,
                            brush = AimobixLogoVector.unitBaseBrush,
                            alpha = strokeFade,
                            style = Stroke(width = 1.9f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }

                if (fillAlpha.value > 0.01f) {
                    drawAimobixMark(
                        fillAlpha = fillAlpha.value,
                        glowIntensity = 0.72f * fillAlpha.value,
                        drawRim = true,
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "Aimobix",
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.4.sp,
                color = AimobixColors.TextPrimary,
                modifier = Modifier.graphicsLayer {
                    alpha = textAlpha.value
                    translationY = (1f - textAlpha.value) * 16f
                },
            )

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = draftBadge,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.5.sp,
                color = AimobixColors.AmberMid.copy(alpha = 0.88f),
                modifier = Modifier.graphicsLayer {
                    alpha = textAlpha.value * 0.9f
                    translationY = (1f - textAlpha.value) * 10f
                },
            )
        }
    }
}
