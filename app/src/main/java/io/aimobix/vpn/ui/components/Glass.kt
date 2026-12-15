package io.aimobix.vpn.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Lightweight glassmorphism system designed specifically for weak/budget Android phones:
 * - Zero expensive per-frame full-screen RenderEffect/blur passes.
 * - Layered translucent fills + warm specular rim borders + soft drifting ambient orbs
 *   run smoothly at 60fps from Android 7 (API 24) through Android 16+.
 */
fun Modifier.glassSurface(
    shape: Shape,
    topAlpha: Float = 0.11f,
    bottomAlpha: Float = 0.045f,
    borderTopAlpha: Float = 0.24f,
    borderBottomAlpha: Float = 0.07f,
    accentTint: Color = AimobixColors.AmberMid,
    borderWidth: Dp = 0.9.dp,
    tintColor: Color = Color(0xFF141118),
    tintAlpha: Float = 0.62f,
): Modifier = this
    .clip(shape)
    .background(tintColor.copy(alpha = tintAlpha))
    .background(
        Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = topAlpha),
                Color.White.copy(alpha = bottomAlpha),
            )
        )
    )
    .border(
        width = borderWidth,
        brush = Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = borderTopAlpha),
                accentTint.copy(alpha = borderTopAlpha * 0.58f),
                Color.White.copy(alpha = borderBottomAlpha),
            )
        ),
        shape = shape,
    )

/**
 * Soft drifting ambient ember & cool-slate light orbs rendered behind all glass surfaces.
 * Uses precomputed static gradients and a single lightweight GPU-friendly canvas pass.
 */
@Composable
fun AmbientGlassBackdrop(
    isConnected: Boolean,
    modifier: Modifier = Modifier,
) {
    val infinite = rememberInfiniteTransition(label = "glassAmbient")
    val drift = infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(9000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "ambientDrift",
    )

    val baseBrush = remember {
        Brush.verticalGradient(
            colors = listOf(
                Color(0xFF120A05),
                Color(0xFF07070B),
                Color(0xFF040407),
            )
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(baseBrush),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val t = drift.value

            val warmColor = if (isConnected) AimobixColors.ConnectedGreen else AimobixColors.FlameOrange
            val secondaryColor = if (isConnected) AimobixColors.AmberGold else AimobixColors.EmberRed

            // Top-right/center warm glass refraction source behind the raised "A" button
            val orb1Center = Offset(
                x = w * (0.28f + t * 0.44f),
                y = h * (0.24f + t * 0.08f),
            )
            val orb1Radius = w * 0.72f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        warmColor.copy(alpha = if (isConnected) 0.16f else 0.18f),
                        warmColor.copy(alpha = 0.04f),
                        Color.Transparent,
                    ),
                    center = orb1Center,
                    radius = orb1Radius,
                ),
                radius = orb1Radius,
                center = orb1Center,
            )

            // Subtle lower ambient glow so bottom glass dock & popup visibly refract light
            val orb2Center = Offset(
                x = w * (0.76f - t * 0.48f),
                y = h * (0.86f - t * 0.06f),
            )
            val orb2Radius = w * 0.68f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        secondaryColor.copy(alpha = 0.13f),
                        AimobixColors.AmberMid.copy(alpha = 0.03f),
                        Color.Transparent,
                    ),
                    center = orb2Center,
                    radius = orb2Radius,
                ),
                radius = orb2Radius,
                center = orb2Center,
            )

            // Soft cool-slate sheen orb for real dark-glass contrast
            val orb3Center = Offset(
                x = w * (0.82f - t * 0.18f),
                y = h * (0.48f + t * 0.10f),
            )
            val orb3Radius = w * 0.56f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF4A6FA5).copy(alpha = 0.08f),
                        Color.Transparent,
                    ),
                    center = orb3Center,
                    radius = orb3Radius,
                ),
                radius = orb3Radius,
                center = orb3Center,
            )
        }
    }
}
