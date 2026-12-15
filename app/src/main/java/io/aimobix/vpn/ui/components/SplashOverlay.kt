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
import androidx.compose.ui.draw.alpha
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
 * Pure-vector entry splash animation:
 * 1. Expanding ambient ember waves
 * 2. Exact stroke draw-on tracing both outer & inner Aimobix A contours
 * 3. Luminous gradient fill bloom + scale bounce
 * 4. Crisp wordmark & draft tag reveal, then silky fade into Home
 *
 * Explicitly consumes all pointer events so tapping during the intro can never
 * pass through to the Connect button underneath. Zero profile/raster image is used.
 */
@Composable
fun SplashOverlay(
    draftBadge: String,
    onFinished: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val drawProgress = remember { Animatable(0f) }
    val fillAlpha = remember { Animatable(0f) }
    val logoScale = remember { Animatable(0.76f) }
    val waveProgress = remember { Animatable(0f) }
    val textAlpha = remember { Animatable(0f) }
    val exitAlpha = remember { Animatable(1f) }
    var isExiting by remember { mutableStateOf(false) }

    fun finishGracefully(fast: Boolean) {
        if (isExiting) return
        isExiting = true
        scope.launch {
            runCatching {
                exitAlpha.animateTo(
                    0f,
                    animationSpec = tween(if (fast) 180 else 360, easing = FastOutSlowInEasing),
                )
            }
            onFinished()
        }
    }

    LaunchedEffect(Unit) {
        try {
            launch {
                waveProgress.animateTo(1f, animationSpec = tween(1450, easing = LinearOutSlowInEasing))
            }
            drawProgress.animateTo(1f, animationSpec = tween(820, easing = FastOutSlowInEasing))
            launch {
                fillAlpha.animateTo(1f, animationSpec = tween(480, easing = FastOutSlowInEasing))
            }
            launch {
                logoScale.animateTo(
                    1f,
                    animationSpec = spring(
                        dampingRatio = 0.56f,
                        stiffness = Spring.StiffnessLow,
                    ),
                )
            }
            delay(220)
            textAlpha.animateTo(1f, animationSpec = tween(420, easing = FastOutSlowInEasing))
            delay(560)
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
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF1F0C02),
                        AimobixColors.Obsidian,
                        Color(0xFF000000),
                    ),
                )
            )
            // Absorb all taps so nothing underneath (like ConnectButton) is triggered during splash.
            .pointerInput(Unit) {
                detectTapGestures {
                    finishGracefully(fast = true)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Canvas(
                modifier = Modifier
                    .size(190.dp)
                    .graphicsLayer {
                        val s = logoScale.value + (1f - exitAlpha.value) * 0.14f
                        scaleX = s
                        scaleY = s
                    }
            ) {
                val minDim = size.minDimension
                val scale = minDim / 100f
                val center = Offset(size.width / 2f, size.height / 2f)

                val wp = waveProgress.value
                listOf(0f, 0.25f).forEach { delayOffset ->
                    val local = ((wp - delayOffset) / (1f - delayOffset)).coerceIn(0f, 1f)
                    if (local > 0f && local < 1f) {
                        drawCircle(
                            color = AimobixColors.FlameOrange.copy(alpha = (1f - local) * 0.35f),
                            radius = (minDim * 0.24f) + local * minDim * 0.55f,
                            center = center,
                            style = Stroke(width = 2.dp.toPx() * (1f - local * 0.6f)),
                        )
                    }
                }

                val outerPath = AimobixLogoVector.buildOuterPath(scale)
                val innerPath = AimobixLogoVector.buildInnerPath(scale)
                val outerMeasure = PathMeasure().apply { setPath(outerPath, true) }
                val innerMeasure = PathMeasure().apply { setPath(innerPath, true) }
                val segOuter = Path()
                val segInner = Path()
                outerMeasure.getSegment(0f, outerMeasure.length * drawProgress.value, segOuter, true)
                innerMeasure.getSegment(0f, innerMeasure.length * drawProgress.value, segInner, true)

                val strokeFade = (1f - fillAlpha.value * 0.72f).coerceIn(0f, 1f)
                if (strokeFade > 0.02f) {
                    val brush = AimobixLogoVector.logoBrush(scale)
                    withTransform({
                        translate(
                            left = (size.width - minDim) / 2f,
                            top = (size.height - minDim) / 2f,
                        )
                    }) {
                        drawPath(
                            path = segOuter,
                            brush = brush,
                            alpha = strokeFade,
                            style = Stroke(
                                width = 2.6f * scale,
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                        drawPath(
                            path = segInner,
                            brush = brush,
                            alpha = strokeFade,
                            style = Stroke(
                                width = 2.0f * scale,
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }
                }

                if (fillAlpha.value > 0.01f) {
                    drawAimobixMark(
                        fillAlpha = fillAlpha.value,
                        glowIntensity = 0.85f * fillAlpha.value,
                        drawRim = true,
                    )
                }
            }

            Spacer(modifier = Modifier.height(22.dp))

            Text(
                text = "Aimobix",
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.5.sp,
                color = AimobixColors.TextPrimary,
                modifier = Modifier
                    .alpha(textAlpha.value)
                    .graphicsLayer {
                        translationY = (1f - textAlpha.value) * 18f
                    },
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = draftBadge,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.6.sp,
                color = AimobixColors.AmberMid.copy(alpha = 0.88f),
                modifier = Modifier
                    .alpha(textAlpha.value * 0.9f)
                    .graphicsLayer {
                        translationY = (1f - textAlpha.value) * 12f
                    },
            )
        }
    }
}
