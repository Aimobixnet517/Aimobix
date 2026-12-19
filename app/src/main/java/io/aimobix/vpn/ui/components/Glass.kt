package io.aimobix.vpn.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Multi-layered Liquid Glass surface system engineered for 60-120fps on all Android GPUs:
 *  - Translucent cool-smoky glass tint core + overhead specular frost highlight
 *    + diagonal refraction glaze + crisp dual-tone 3D bevel rim border.
 *  - Zero expensive full-screen RenderEffect blurs so budget phones stay silky smooth.
 */
fun Modifier.glassSurface(
    shape: Shape,
    topAlpha: Float = 0.16f,
    bottomAlpha: Float = 0.05f,
    borderTopAlpha: Float = 0.36f,
    borderBottomAlpha: Float = 0.09f,
    accentTint: Color = AimobixColors.AmberMid,
    borderWidth: Dp = 1.dp,
    tintColor: Color = Color(0xFF151624),
    tintAlpha: Float = 0.44f,
): Modifier = this
    .clip(shape)
    .background(tintColor.copy(alpha = tintAlpha))
    .background(
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = topAlpha),
                0.28f to Color.White.copy(alpha = topAlpha * 0.45f),
                0.70f to Color.Transparent,
                1.00f to accentTint.copy(alpha = bottomAlpha),
            )
        )
    )
    .background(
        Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = topAlpha * 0.42f),
                Color.Transparent,
                Color(0xFF9AC5FF).copy(alpha = bottomAlpha * 0.7f),
            )
        )
    )
    .border(
        width = borderWidth,
        brush = Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = borderTopAlpha),
                0.38f to accentTint.copy(alpha = borderTopAlpha * 0.56f),
                0.72f to Color.White.copy(alpha = borderBottomAlpha * 0.75f),
                1.00f to Color(0xFFB5D6FF).copy(alpha = borderBottomAlpha * 1.45f),
            )
        ),
        shape = shape,
    )

/**
 * Rich, luminous liquid-glass atmospheric backdrop with 4 slow-drifting refractive light orbs
 * so every translucent surface, 3D glass icon, dock pill, and connect orb genuinely catches light.
 */
@Composable
fun AmbientGlassBackdrop(
    isConnected: Boolean,
    modifier: Modifier = Modifier,
) {
    val infinite = rememberInfiniteTransition(label = "liquidGlassAmbient")
    val drift = infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(10500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "ambientDrift",
    )
    val driftSlow = infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(15000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "ambientDriftSlow",
    )

    val baseBrush = remember {
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to Color(0xFF101322),
                0.35f to Color(0xFF0A0B14),
                0.72f to Color(0xFF07070D),
                1.00f to Color(0xFF05050A),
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
            val s = driftSlow.value

            val primaryGlow = if (isConnected) AimobixColors.ConnectedGreen else AimobixColors.FlameOrange
            val secondaryGlow = if (isConnected) Color(0xFF38BDF8) else AimobixColors.AmberGold
            val coolGlow = if (isConnected) Color(0xFF10B981) else AimobixColors.EmberRed

            // 1. Primary optical refraction orb behind the raised glass connect medallion
            val orb1Center = Offset(
                x = w * (0.28f + t * 0.44f),
                y = h * (0.23f + s * 0.08f),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        primaryGlow.copy(alpha = 0.25f),
                        primaryGlow.copy(alpha = 0.07f),
                        Color.Transparent,
                    ),
                    center = orb1Center,
                    radius = w * 0.78f,
                ),
                radius = w * 0.78f,
                center = orb1Center,
            )

            // 2. Sapphire-indigo glass depth orb at top-end (gives social icons rich refraction!)
            val orb2Center = Offset(
                x = w * (0.86f - s * 0.26f),
                y = h * (0.10f + t * 0.14f),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        coolGlow.copy(alpha = 0.22f),
                        AimobixColors.FlameOrange.copy(alpha = 0.09f),
                        Color.Transparent,
                    ),
                    center = orb2Center,
                    radius = w * 0.64f,
                ),
                radius = w * 0.64f,
                center = orb2Center,
            )

            // 3. Lower warm caustic orb behind the frosted floating bottom dock
            val orb3Center = Offset(
                x = w * (0.72f - t * 0.44f),
                y = h * (0.84f - s * 0.06f),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        secondaryGlow.copy(alpha = 0.18f),
                        AimobixColors.EmberRed.copy(alpha = if (isConnected) 0.02f else 0.08f),
                        Color.Transparent,
                    ),
                    center = orb3Center,
                    radius = w * 0.72f,
                ),
                radius = w * 0.72f,
                center = orb3Center,
            )

            // 4. Mid-left cool ice sheen orb enhancing card transparency contrast
            val orb4Center = Offset(
                x = w * (0.12f + s * 0.22f),
                y = h * (0.56f + t * 0.08f),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF38BDF8).copy(alpha = 0.12f),
                        Color.Transparent,
                    ),
                    center = orb4Center,
                    radius = w * 0.56f,
                ),
                radius = w * 0.56f,
                center = orb4Center,
            )

            // Subtle diagonal specular glaze veil across the whole viewport
            drawRect(
                brush = Brush.linearGradient(
                    colorStops = arrayOf(
                        0.00f to Color.White.copy(alpha = 0.045f),
                        0.34f to Color.Transparent,
                        0.68f to Color(0xFF9AC5FF).copy(alpha = 0.022f),
                        1.00f to Color.Transparent,
                    ),
                    start = Offset(0f, 0f),
                    end = Offset(w, h),
                )
            )
        }
    }
}

/**
 * Custom sculpted liquid-glass toggle switch with glossy 3D thumb & silky spring travel.
 */
@Composable
fun GlassToggleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    activeAccent: Color = AimobixColors.AmberMid,
    enabled: Boolean = true,
) {
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 22.dp else 2.dp,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessMedium),
        label = "glassSwitchOffset",
    )
    val trackGlow by animateColorAsState(
        targetValue = if (checked) activeAccent.copy(alpha = 0.42f) else Color.White.copy(alpha = 0.07f),
        animationSpec = tween(220),
        label = "glassSwitchTrack",
    )
    val rimColor by animateColorAsState(
        targetValue = if (checked) AimobixColors.AmberGold.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.24f),
        animationSpec = tween(220),
        label = "glassSwitchRim",
    )

    Box(
        modifier = modifier
            .width(52.dp)
            .height(30.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(trackGlow)
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.16f),
                        Color.Transparent,
                        Color.Black.copy(alpha = 0.18f),
                    )
                )
            )
            .border(1.dp, rimColor, RoundedCornerShape(percent = 50))
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(24.dp)
                .shadow(
                    elevation = 4.dp,
                    shape = CircleShape,
                    ambientColor = if (checked) activeAccent else Color.Black,
                    spotColor = if (checked) activeAccent else Color.Black,
                )
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = if (checked) {
                            listOf(
                                Color(0xFFFFFCEB),
                                Color(0xFFFFD86B),
                                activeAccent,
                            )
                        } else {
                            listOf(
                                Color(0xFFF3F6FF),
                                Color(0xFFBAC4D6),
                                Color(0xFF6B7487),
                            )
                        },
                        center = Offset(10f, 8f),
                        radius = 30f,
                    )
                )
                .border(0.8.dp, Color.White.copy(alpha = 0.65f), CircleShape),
        )
    }
}
