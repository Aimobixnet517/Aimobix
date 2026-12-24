package io.aimobix.vpn.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Custom 3D Liquid Glass Icon Library:
 * Every icon sits inside or is rendered as a sculpted optical glass jewel with:
 *  - Soft colored subsurface drop glow
 *  - Translucent 3D dome body gradient
 *  - Curved top specular glass reflection crescent
 *  - Bottom caustic bounce light
 *  - Crisp dual-tone metallic-glass bevel rim
 *  - Razor-sharp pure Compose vector glyphs (silky at 60-120fps); the Lantern & Proton
 *    method badges seat their official raster artwork inside the same sculpted glass lens.
 */

@Composable
fun GlassOrbIconButton(
    contentDescription: String,
    accentTop: Color,
    accentBottom: Color,
    glowColor: Color,
    size: Dp = 42.dp,
    onClick: () -> Unit,
    drawGlyph: DrawScope.() -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.87f else 1f,
        animationSpec = spring(dampingRatio = 0.48f, stiffness = Spring.StiffnessMedium),
        label = "glassOrbScale",
    )

    Box(
        modifier = Modifier
            .size(size)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .semantics { this.contentDescription = contentDescription }
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(size)) {
            draw3DGlassLens(
                accentTop = accentTop,
                accentBottom = accentBottom,
                glowColor = glowColor,
                pressed = pressed,
            )
            drawGlyph()
        }
    }
}

@Composable
fun GlassIconBadge(
    accentTop: Color,
    accentBottom: Color,
    glowColor: Color,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier,
    drawGlyph: DrawScope.() -> Unit,
) {
    Canvas(modifier = modifier.size(size)) {
        draw3DGlassLens(
            accentTop = accentTop,
            accentBottom = accentBottom,
            glowColor = glowColor,
            pressed = false,
        )
        drawGlyph()
    }
}

/** Draws a sculpted 3D rounded-glass squircle lens with specular dome & bottom caustic bounce. */
private fun DrawScope.draw3DGlassLens(
    accentTop: Color,
    accentBottom: Color,
    glowColor: Color,
    pressed: Boolean,
) {
    val w = size.width
    val h = size.height
    val inset = w * 0.08f
    val bodyW = w - inset * 2f
    val bodyH = h - inset * 2f
    val corner = bodyW * 0.34f

    // 1. Subsurface colored ambient glow floating beneath the glass jewel
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                glowColor.copy(alpha = if (pressed) 0.48f else 0.34f),
                glowColor.copy(alpha = 0.08f),
                Color.Transparent,
            ),
            center = Offset(w * 0.5f, h * 0.60f),
            radius = w * 0.62f,
        ),
        radius = w * 0.62f,
        center = Offset(w * 0.5f, h * 0.60f),
    )

    // 2. Main translucent 3D liquid glass body
    drawRoundRect(
        brush = Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to accentTop.copy(alpha = 0.62f),
                0.48f to accentBottom.copy(alpha = 0.40f),
                1.00f to Color(0xFF0A0C16).copy(alpha = 0.68f),
            ),
            start = Offset(inset, inset),
            end = Offset(w - inset, h - inset),
        ),
        topLeft = Offset(inset, inset),
        size = Size(bodyW, bodyH),
        cornerRadius = CornerRadius(corner, corner),
    )

    // 3. Inner bright radial sheen for spherical 3D optical depth
    drawRoundRect(
        brush = Brush.radialGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.32f),
                accentTop.copy(alpha = 0.14f),
                Color.Transparent,
            ),
            center = Offset(w * 0.36f, h * 0.28f),
            radius = w * 0.56f,
        ),
        topLeft = Offset(inset, inset),
        size = Size(bodyW, bodyH),
        cornerRadius = CornerRadius(corner, corner),
    )

    // 4. Curved upper specular dome highlight (glossy liquid-glass catchlight)
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.48f),
                Color.White.copy(alpha = 0.05f),
            ),
            startY = inset + bodyH * 0.04f,
            endY = inset + bodyH * 0.46f,
        ),
        topLeft = Offset(inset + bodyW * 0.12f, inset + bodyH * 0.05f),
        size = Size(bodyW * 0.76f, bodyH * 0.38f),
        cornerRadius = CornerRadius(corner * 0.78f, corner * 0.78f),
    )

    // 5. Bottom internal caustic bounce arc
    drawArc(
        color = glowColor.copy(alpha = 0.55f),
        startAngle = 22f,
        sweepAngle = 136f,
        useCenter = false,
        topLeft = Offset(inset + bodyW * 0.12f, inset + bodyH * 0.18f),
        size = Size(bodyW * 0.76f, bodyH * 0.76f),
        style = Stroke(width = w * 0.032f, cap = StrokeCap.Round),
    )

    // 6. Dual-tone crisp 3D bevel rim border
    drawRoundRect(
        brush = Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = 0.72f),
                0.36f to accentTop.copy(alpha = 0.42f),
                0.70f to Color.White.copy(alpha = 0.14f),
                1.00f to glowColor.copy(alpha = 0.58f),
            ),
            start = Offset(inset, inset),
            end = Offset(w - inset, h - inset),
        ),
        topLeft = Offset(inset, inset),
        size = Size(bodyW, bodyH),
        cornerRadius = CornerRadius(corner, corner),
        style = Stroke(width = w * 0.034f),
    )
}

/** 3D Liquid Glass GitHub Icon button. */
@Composable
fun GitHubGlassIcon(
    size: Dp = 42.dp,
    onClick: () -> Unit,
) {
    GlassOrbIconButton(
        contentDescription = "GitHub",
        accentTop = Color(0xFFBFC8DF),
        accentBottom = Color(0xFF3E455C),
        glowColor = Color(0xFF9EB4FF),
        size = size,
        onClick = onClick,
    ) {
        drawGitHubGlyph()
    }
}

/** 3D Liquid Glass Telegram Icon button. */
@Composable
fun TelegramGlassIcon(
    size: Dp = 42.dp,
    onClick: () -> Unit,
) {
    GlassOrbIconButton(
        contentDescription = "Telegram",
        accentTop = Color(0xFF5CE1FF),
        accentBottom = Color(0xFF1D6FE2),
        glowColor = Color(0xFF38BDF8),
        size = size,
        onClick = onClick,
    ) {
        drawTelegramGlyph()
    }
}

/** 3D Liquid Glass YouTube Icon button. */
@Composable
fun YouTubeGlassIcon(
    size: Dp = 42.dp,
    onClick: () -> Unit,
) {
    GlassOrbIconButton(
        contentDescription = "YouTube",
        accentTop = Color(0xFFFF6B7A),
        accentBottom = Color(0xFFC8142C),
        glowColor = Color(0xFFFF334B),
        size = size,
        onClick = onClick,
    ) {
        drawYouTubeGlyph()
    }
}

/** Sculpted 3D YouTube glass badge (non-clickable, for dialogs/lists). */
@Composable
fun YouTubeGlassBadge(size: Dp = 42.dp) {
    GlassIconBadge(
        accentTop = Color(0xFFFF6B7A),
        accentBottom = Color(0xFFC8142C),
        glowColor = Color(0xFFFF334B),
        size = size,
    ) {
        drawYouTubeGlyph()
    }
}

/** Sculpted 3D Lantern glass badge (for Method selector) carrying the official Lantern artwork. */
@Composable
fun LanternGlassBadge(size: Dp = 38.dp) {
    val palette = AimobixColors.ActivePalette
    Box(modifier = Modifier.size(size)) {
        GlassIconBadge(
            accentTop = palette.bright,
            accentBottom = palette.deep,
            glowColor = palette.mid,
            size = size,
        ) { /* lens only — the artwork overlays it */ }
        Image(
            painter = painterResource(io.aimobix.vpn.R.drawable.ic_method_lantern),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(size)
                .padding(size * 0.08f)
                .clip(CircleShape),
        )
    }
}

/** Sculpted 3D DNS Scanner radar/globe glass badge, tinted to the active app theme. */
@Composable
fun DnsGlassBadge(size: Dp = 38.dp) {
    val palette = AimobixColors.ActivePalette
    val top = androidx.compose.ui.graphics.lerp(palette.bright, Color(0xFF45E3C6), 0.42f)
    val bottom = androidx.compose.ui.graphics.lerp(palette.deep, Color(0xFF0E7C6B), 0.46f)
    val glow = androidx.compose.ui.graphics.lerp(palette.primary, Color(0xFF10B981), 0.40f)
    GlassIconBadge(
        accentTop = top,
        accentBottom = bottom,
        glowColor = glow,
        size = size,
    ) {
        drawDnsRadarGlyph()
    }
}

private fun DrawScope.drawDnsRadarGlyph() {
    val cx = size.width / 2f
    val cy = size.height / 2f
    val r = size.minDimension * 0.30f
    drawCircle(
        color = Color.White.copy(alpha = 0.92f),
        radius = r,
        center = Offset(cx, cy),
        style = Stroke(width = size.minDimension * 0.06f),
    )
    drawCircle(
        color = Color.White.copy(alpha = 0.58f),
        radius = r * 0.56f,
        center = Offset(cx, cy),
        style = Stroke(width = size.minDimension * 0.045f),
    )
    drawLine(
        color = Color.White.copy(alpha = 0.96f),
        start = Offset(cx, cy),
        end = Offset(cx + r * 0.72f, cy - r * 0.62f),
        strokeWidth = size.minDimension * 0.065f,
        cap = StrokeCap.Round,
    )
    drawCircle(
        color = Color.White,
        radius = size.minDimension * 0.065f,
        center = Offset(cx, cy),
    )
}

/** Sculpted 3D Proton VPN glass badge carrying the gradient prism artwork, seated on the themed lens. */
@Composable
fun ProtonGlassBadge(size: Dp = 38.dp) {
    val palette = AimobixColors.ActivePalette
    // Keep both badges cohesive with the active theme while giving Proton a crisp cool-violet prism sheen
    val top = androidx.compose.ui.graphics.lerp(palette.bright, Color(0xFF9F8CFF), 0.36f)
    val bottom = androidx.compose.ui.graphics.lerp(palette.deep, Color(0xFF4C33D6), 0.42f)
    val glow = androidx.compose.ui.graphics.lerp(palette.primary, Color(0xFF7B61FF), 0.38f)
    Box(modifier = Modifier.size(size)) {
        GlassIconBadge(
            accentTop = top,
            accentBottom = bottom,
            glowColor = glow,
            size = size,
        ) { /* lens only — the artwork overlays it */ }
        Image(
            painter = painterResource(io.aimobix.vpn.R.drawable.ic_method_proton),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(size)
                .padding(size * 0.08f)
                // Same corner radius as the glass lens body (bodyW * 0.34) so the
                // artwork seats flush inside the bezel instead of overhanging it.
                .clip(RoundedCornerShape(percent = 34)),
        )
    }
}

/** Sculpted 3D Mozilla VPN glass badge carrying the fox artwork, seated on the themed lens. */
@Composable
fun MozillaGlassBadge(size: Dp = 38.dp) {
    val palette = AimobixColors.ActivePalette
    // Firefox-orange sheen layered onto the active theme's palette
    val top = androidx.compose.ui.graphics.lerp(palette.bright, Color(0xFFFF9A3C), 0.40f)
    val bottom = androidx.compose.ui.graphics.lerp(palette.deep, Color(0xFFE4400F), 0.44f)
    val glow = androidx.compose.ui.graphics.lerp(palette.primary, Color(0xFFFF6611), 0.40f)
    Box(modifier = Modifier.size(size)) {
        GlassIconBadge(
            accentTop = top,
            accentBottom = bottom,
            glowColor = glow,
            size = size,
        ) { /* lens only — the artwork overlays it */ }
        Image(
            painter = painterResource(io.aimobix.vpn.R.drawable.ic_method_mozilla),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(size)
                .padding(size * 0.08f)
                .clip(RoundedCornerShape(percent = 34)),
        )
    }
}

/** Google Script glass badge: the «GS» monogram on a blue→green Google-tinted lens. */
@Composable
fun GoogleScriptGlassBadge(size: Dp = 38.dp) {
    val palette = AimobixColors.ActivePalette
    // Google’s blue→green pulled onto the active theme’s palette
    val top = androidx.compose.ui.graphics.lerp(palette.bright, Color(0xFF4285F4), 0.55f)
    val bottom = androidx.compose.ui.graphics.lerp(palette.deep, Color(0xFF34A853), 0.55f)
    val glow = androidx.compose.ui.graphics.lerp(palette.primary, Color(0xFFFBBC05), 0.35f)
    Box(modifier = Modifier.size(size)) {
        GlassIconBadge(
            accentTop = top,
            accentBottom = bottom,
            glowColor = glow,
            size = size,
        ) { /* lens only — the artwork overlays it */ }
        Image(
            painter = painterResource(io.aimobix.vpn.R.drawable.ic_method_googlescript),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(size)
                .padding(size * 0.10f)
                .clip(RoundedCornerShape(percent = 30)),
        )
    }
}

/** Sculpted 3D Server Configs glass icon (for Configs tab & sheet). */
@Composable
fun ConfigsGlassBadge(
    size: Dp = 24.dp,
    isActive: Boolean = false,
) {
    val top = if (isActive) Color(0xFF7AF5CA) else Color(0xFF9AC8FF)
    val bottom = if (isActive) Color(0xFF0E8E66) else Color(0xFF2B4E8A)
    val glow = if (isActive) AimobixColors.ConnectedGreen else Color(0xFF60A5FA)
    GlassIconBadge(
        accentTop = top,
        accentBottom = bottom,
        glowColor = glow,
        size = size,
    ) {
        drawServerStackGlyph()
    }
}

/** Sculpted 3D Glass icon badge for Settings rows (routing). */
@Composable
fun RoutingGlassBadge(size: Dp = 36.dp) {
    GlassIconBadge(
        accentTop = Color(0xFF6EE7B7),
        accentBottom = Color(0xFF0C7C59),
        glowColor = AimobixColors.ConnectedGreen,
        size = size,
    ) {
        drawRoutingGlyph()
    }
}

/** Sculpted 3D Glass icon badge for Settings rows (IP refresh). */
@Composable
fun GlobeGlassBadge(size: Dp = 36.dp) {
    GlassIconBadge(
        accentTop = Color(0xFF7DD3FC),
        accentBottom = Color(0xFF2563EB),
        glowColor = Color(0xFF38BDF8),
        size = size,
    ) {
        drawGlobeGlyph()
    }
}

/** Sculpted 3D Glass icon badge for Settings rows (language). */
@Composable
fun LanguageGlassBadge(size: Dp = 36.dp) {
    GlassIconBadge(
        accentTop = Color(0xFFD8B4FE),
        accentBottom = Color(0xFF6D28D9),
        glowColor = Color(0xFFA78BFA),
        size = size,
    ) {
        drawLanguageGlyph()
    }
}

/** Crisp 3D Glass Home icon for bottom dock. */
@Composable
fun HomeGlassGlyph(
    selected: Boolean,
    size: Dp = 22.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val fillBrush = if (selected) {
            Brush.verticalGradient(listOf(Color(0xFFFFF4B8), AimobixColors.AmberMid, AimobixColors.FlameOrange))
        } else {
            Brush.verticalGradient(listOf(Color(0xFFD4D8EA), Color(0xFF7E849C)))
        }
        val house = Path().apply {
            moveTo(w * 0.50f, h * 0.14f)
            lineTo(w * 0.88f, h * 0.45f)
            lineTo(w * 0.78f, h * 0.45f)
            lineTo(w * 0.78f, h * 0.84f)
            cubicTo(w * 0.78f, h * 0.89f, w * 0.74f, h * 0.90f, w * 0.68f, h * 0.90f)
            lineTo(w * 0.58f, h * 0.90f)
            lineTo(w * 0.58f, h * 0.62f)
            lineTo(w * 0.42f, h * 0.62f)
            lineTo(w * 0.42f, h * 0.90f)
            lineTo(w * 0.32f, h * 0.90f)
            cubicTo(w * 0.26f, h * 0.90f, w * 0.22f, h * 0.89f, w * 0.22f, h * 0.84f)
            lineTo(w * 0.22f, h * 0.45f)
            lineTo(w * 0.12f, h * 0.45f)
            close()
        }
        if (selected) {
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(AimobixColors.AmberMid.copy(alpha = 0.45f), Color.Transparent),
                    center = Offset(w * 0.5f, h * 0.55f),
                    radius = w * 0.66f,
                ),
                radius = w * 0.66f,
                center = Offset(w * 0.5f, h * 0.55f),
            )
        }
        drawPath(house, brush = fillBrush, alpha = if (selected) 0.96f else 0.76f)
        drawPath(
            house,
            color = Color.White.copy(alpha = if (selected) 0.65f else 0.28f),
            style = Stroke(width = w * 0.045f, join = StrokeJoin.Round),
        )
    }
}

/** Crisp 3D Glass Settings sliders/gear icon for bottom dock. */
@Composable
fun SettingsGlassGlyph(
    selected: Boolean,
    size: Dp = 22.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val brush = if (selected) {
            Brush.linearGradient(listOf(Color(0xFFFFF4B8), AimobixColors.AmberMid, AimobixColors.FlameOrange))
        } else {
            Brush.linearGradient(listOf(Color(0xFFD4D8EA), Color(0xFF7E849C)))
        }
        if (selected) {
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(AimobixColors.AmberMid.copy(alpha = 0.42f), Color.Transparent),
                    center = Offset(w * 0.5f, h * 0.52f),
                    radius = w * 0.66f,
                ),
                radius = w * 0.66f,
                center = Offset(w * 0.5f, h * 0.52f),
            )
        }
        val stroke = Stroke(width = w * 0.095f, cap = StrokeCap.Round)
        drawLine(brush, Offset(w * 0.16f, h * 0.28f), Offset(w * 0.84f, h * 0.28f), strokeWidth = stroke.width, cap = StrokeCap.Round)
        drawLine(brush, Offset(w * 0.16f, h * 0.52f), Offset(w * 0.84f, h * 0.52f), strokeWidth = stroke.width, cap = StrokeCap.Round)
        drawLine(brush, Offset(w * 0.16f, h * 0.76f), Offset(w * 0.84f, h * 0.76f), strokeWidth = stroke.width, cap = StrokeCap.Round)

        // Sculpted glass knobs
        val knobs = listOf(Offset(w * 0.66f, h * 0.28f), Offset(w * 0.34f, h * 0.52f), Offset(w * 0.62f, h * 0.76f))
        for (k in knobs) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = if (selected) listOf(Color(0xFFFFFBEA), AimobixColors.AmberGold, AimobixColors.FlameOrange)
                    else listOf(Color.White, Color(0xFFAEB6CC), Color(0xFF646C84)),
                    center = Offset(k.x - w * 0.04f, k.y - h * 0.04f),
                    radius = w * 0.18f,
                ),
                radius = w * 0.125f,
                center = k,
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.72f),
                radius = w * 0.125f,
                center = k,
                style = Stroke(width = w * 0.03f),
            )
        }
    }
}

/** Crisp glass circular refresh vector glyph (rotates cleanly via caller graphicsLayer). */
@Composable
fun RefreshGlassGlyph(
    tint: Color = Color.White,
    size: Dp = 18.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val pad = w * 0.16f
        val strokeW = w * 0.11f
        drawArc(
            color = tint,
            startAngle = -50f,
            sweepAngle = 290f,
            useCenter = false,
            topLeft = Offset(pad, pad),
            size = Size(w - pad * 2f, h - pad * 2f),
            style = Stroke(width = strokeW, cap = StrokeCap.Round),
        )
        val arrow = Path().apply {
            moveTo(w * 0.64f, h * 0.14f)
            lineTo(w * 0.86f, h * 0.24f)
            lineTo(w * 0.68f, h * 0.38f)
        }
        drawPath(
            arrow,
            color = tint,
            style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

private fun DrawScope.drawGitHubGlyph() {
    val w = size.width
    val h = size.height
    withTransform({
        translate(left = w * 0.24f, top = h * 0.23f)
        scale(scaleX = (w * 0.52f) / 24f, scaleY = (h * 0.52f) / 24f, pivot = Offset.Zero)
    }) {
        // Soft drop shadow for 3D embossed lift
        val cat = Path().apply {
            moveTo(12f, 2f)
            cubicTo(6.48f, 2f, 2f, 6.58f, 2f, 12.22f)
            cubicTo(2f, 16.73f, 4.87f, 20.56f, 8.84f, 21.91f)
            cubicTo(9.34f, 22f, 9.52f, 21.69f, 9.52f, 21.42f)
            cubicTo(9.52f, 21.18f, 9.51f, 20.54f, 9.51f, 19.69f)
            cubicTo(6.73f, 20.31f, 6.14f, 18.32f, 6.14f, 18.32f)
            cubicTo(5.68f, 17.14f, 5.03f, 16.82f, 5.03f, 16.82f)
            cubicTo(4.12f, 16.19f, 5.10f, 16.20f, 5.10f, 16.20f)
            cubicTo(6.10f, 16.27f, 6.63f, 17.26f, 6.63f, 17.26f)
            cubicTo(7.52f, 18.82f, 8.97f, 18.37f, 9.54f, 18.11f)
            cubicTo(9.63f, 17.45f, 9.89f, 17f, 10.17f, 16.75f)
            cubicTo(7.95f, 16.49f, 5.62f, 15.61f, 5.62f, 11.70f)
            cubicTo(5.62f, 10.58f, 6.01f, 9.67f, 6.65f, 8.96f)
            cubicTo(6.55f, 8.70f, 6.20f, 7.66f, 6.75f, 6.25f)
            cubicTo(6.75f, 6.25f, 7.59f, 5.97f, 9.50f, 7.30f)
            cubicTo(10.30f, 7.07f, 11.15f, 6.96f, 12f, 6.95f)
            cubicTo(12.85f, 6.96f, 13.70f, 7.07f, 14.50f, 7.30f)
            cubicTo(16.41f, 5.97f, 17.25f, 6.25f, 17.25f, 6.25f)
            cubicTo(17.80f, 7.66f, 17.45f, 8.70f, 17.35f, 8.96f)
            cubicTo(17.99f, 9.67f, 18.38f, 10.58f, 18.38f, 11.70f)
            cubicTo(18.38f, 15.62f, 16.04f, 16.49f, 13.82f, 16.74f)
            cubicTo(14.17f, 17.05f, 14.49f, 17.66f, 14.49f, 18.60f)
            cubicTo(14.49f, 19.95f, 14.48f, 21.03f, 14.48f, 21.42f)
            cubicTo(14.48f, 21.69f, 14.66f, 22.01f, 15.17f, 21.91f)
            cubicTo(19.14f, 20.55f, 22f, 16.72f, 22f, 12.22f)
            cubicTo(22f, 6.58f, 17.52f, 2f, 12f, 2f)
            close()
        }
        drawPath(cat, color = Color(0xFF0A0D18).copy(alpha = 0.45f))
        withTransform({ translate(top = -0.7f) }) {
            drawPath(
                cat,
                brush = Brush.verticalGradient(listOf(Color.White, Color(0xFFE1E8FF))),
            )
        }
    }
}

private fun DrawScope.drawTelegramGlyph() {
    val w = size.width
    val h = size.height
    val plane = Path().apply {
        moveTo(w * 0.76f, h * 0.28f)
        lineTo(w * 0.22f, h * 0.49f)
        lineTo(w * 0.43f, h * 0.56f)
        lineTo(w * 0.70f, h * 0.36f)
        lineTo(w * 0.50f, h * 0.60f)
        lineTo(w * 0.67f, h * 0.74f)
        close()
    }
    val tail = Path().apply {
        moveTo(w * 0.43f, h * 0.56f)
        lineTo(w * 0.47f, h * 0.73f)
        lineTo(w * 0.54f, h * 0.64f)
        close()
    }
    // Slight shadow beneath for 3D floating depth
    withTransform({ translate(top = h * 0.03f) }) {
        drawPath(plane, color = Color(0xFF041C3A).copy(alpha = 0.42f))
    }
    drawPath(tail, color = Color(0xFFD6EFFF))
    drawPath(
        plane,
        brush = Brush.linearGradient(
            colors = listOf(Color.White, Color(0xFFDFF7FF)),
            start = Offset(w * 0.25f, h * 0.28f),
            end = Offset(w * 0.76f, h * 0.74f),
        ),
    )
}

private fun DrawScope.drawYouTubeGlyph() {
    val w = size.width
    val h = size.height
    // Subtle dark embossed shadow
    drawRoundRect(
        color = Color(0xFF2B0007).copy(alpha = 0.42f),
        topLeft = Offset(w * 0.24f, h * 0.35f),
        size = Size(w * 0.52f, h * 0.35f),
        cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
    )
    // Glossy inner white play frame
    drawRoundRect(
        brush = Brush.verticalGradient(listOf(Color.White, Color(0xFFFFE5E8))),
        topLeft = Offset(w * 0.24f, h * 0.32f),
        size = Size(w * 0.52f, h * 0.35f),
        cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
    )
    // Sculpted ruby play triangle
    val play = Path().apply {
        moveTo(w * 0.45f, h * 0.415f)
        lineTo(w * 0.60f, h * 0.495f)
        lineTo(w * 0.45f, h * 0.575f)
        close()
    }
    drawPath(
        play,
        brush = Brush.linearGradient(listOf(Color(0xFFFF3B50), Color(0xFFC8142C))),
    )
}

private fun DrawScope.drawServerStackGlyph() {
    val w = size.width
    val h = size.height
    val rows = listOf(0.28f, 0.48f, 0.68f)
    for (yFrac in rows) {
        drawRoundRect(
            color = Color.White.copy(alpha = 0.92f),
            topLeft = Offset(w * 0.24f, h * (yFrac - 0.05f)),
            size = Size(w * 0.52f, h * 0.12f),
            cornerRadius = CornerRadius(w * 0.05f, w * 0.05f),
        )
        drawCircle(
            color = Color(0xFF0A2A20).copy(alpha = 0.72f),
            radius = w * 0.032f,
            center = Offset(w * 0.34f, h * (yFrac + 0.01f)),
        )
    }
}

private fun DrawScope.drawRoutingGlyph() {
    val w = size.width
    val h = size.height
    val p = Path().apply {
        moveTo(w * 0.26f, h * 0.70f)
        cubicTo(w * 0.46f, h * 0.70f, w * 0.48f, h * 0.32f, w * 0.74f, h * 0.32f)
    }
    drawPath(p, color = Color.White, style = Stroke(width = w * 0.085f, cap = StrokeCap.Round))
    drawCircle(color = Color.White, radius = w * 0.085f, center = Offset(w * 0.26f, h * 0.70f))
    drawCircle(color = Color.White, radius = w * 0.085f, center = Offset(w * 0.74f, h * 0.32f))
    drawCircle(color = Color.White.copy(alpha = 0.72f), radius = w * 0.065f, center = Offset(w * 0.74f, h * 0.68f))
    drawLine(
        color = Color.White.copy(alpha = 0.72f),
        start = Offset(w * 0.50f, h * 0.56f),
        end = Offset(w * 0.68f, h * 0.66f),
        strokeWidth = w * 0.06f,
        cap = StrokeCap.Round,
    )
}

private fun DrawScope.drawGlobeGlyph() {
    val w = size.width
    val h = size.height
    val r = w * 0.28f
    val c = Offset(w * 0.5f, h * 0.5f)
    drawCircle(Color.White, radius = r, center = c, style = Stroke(width = w * 0.065f))
    drawOval(
        color = Color.White,
        topLeft = Offset(c.x - r * 0.48f, c.y - r),
        size = Size(r * 0.96f, r * 2f),
        style = Stroke(width = w * 0.055f),
    )
    drawLine(Color.White, Offset(c.x - r, c.y), Offset(c.x + r, c.y), strokeWidth = w * 0.055f)
}

private fun DrawScope.drawLanguageGlyph() {
    val w = size.width
    val h = size.height
    drawRoundRect(
        color = Color.White.copy(alpha = 0.92f),
        topLeft = Offset(w * 0.24f, h * 0.28f),
        size = Size(w * 0.36f, h * 0.28f),
        cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
        style = Stroke(width = w * 0.06f),
    )
    drawRoundRect(
        color = Color.White,
        topLeft = Offset(w * 0.42f, h * 0.46f),
        size = Size(w * 0.34f, h * 0.26f),
        cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
    )
}
