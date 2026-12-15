package io.aimobix.vpn.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Canonical pure-vector representation of the Aimobix "A" mark (viewBox 0..100).
 * No raster/profile image is used anywhere — crisp at every resolution and fully animatable.
 */
object AimobixLogoVector {

    fun buildOuterPath(scale: Float = 1f): Path = Path().apply {
        moveTo(46.69f * scale, 11.97f * scale)
        lineTo(46.69f * scale, 21.43f * scale)
        quadraticTo(47.69f * scale, 21.65f * scale, 49.25f * scale, 20.38f * scale)
        cubicTo(
            51.35f * scale, 18.95f * scale,
            54.65f * scale, 19.10f * scale,
            56.60f * scale, 21.05f * scale,
        )
        lineTo(90.02f * scale, 81.75f * scale)
        quadraticTo(93.65f * scale, 87.37f * scale, 88.69f * scale, 88.23f * scale)
        quadraticTo(86.05f * scale, 88.49f * scale, 83.40f * scale, 87.04f * scale)
        lineTo(53.31f * scale, 73.15f * scale)
        quadraticTo(50.00f * scale, 71.50f * scale, 46.69f * scale, 73.15f * scale)
        lineTo(16.60f * scale, 87.04f * scale)
        quadraticTo(13.95f * scale, 88.49f * scale, 11.31f * scale, 88.23f * scale)
        quadraticTo(6.35f * scale, 87.37f * scale, 9.98f * scale, 81.75f * scale)
        close()
    }

    fun buildInnerPath(scale: Float = 1f): Path = Path().apply {
        moveTo(48.81f * scale, 42.06f * scale)
        lineTo(31.28f * scale, 69.05f * scale)
        quadraticTo(29.30f * scale, 71.96f * scale, 33.00f * scale, 70.77f * scale)
        lineTo(47.69f * scale, 65.41f * scale)
        quadraticTo(50.00f * scale, 64.42f * scale, 52.31f * scale, 65.41f * scale)
        lineTo(67.00f * scale, 70.77f * scale)
        quadraticTo(70.70f * scale, 71.96f * scale, 68.72f * scale, 69.05f * scale)
        lineTo(50.79f * scale, 42.06f * scale)
        quadraticTo(49.80f * scale, 40.08f * scale, 48.81f * scale, 42.06f * scale)
        close()
    }

    fun buildFullPath(scale: Float = 1f): Path = Path().apply {
        fillType = PathFillType.EvenOdd
        addPath(buildOuterPath(scale))
        addPath(buildInnerPath(scale))
    }

    fun logoBrush(scale: Float, connectedBlend: Float = 0f): Brush {
        val topColor = lerpColor(AimobixColors.AmberGold, Color(0xFFFFF08A), connectedBlend)
        val midColor = lerpColor(AimobixColors.AmberMid, Color(0xFFFFB52E), connectedBlend)
        val lowColor = lerpColor(AimobixColors.FlameOrange, Color(0xFFFF7A18), connectedBlend)
        val endColor = lerpColor(AimobixColors.EmberRed, Color(0xFFFF4508), connectedBlend)
        return Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to topColor,
                0.34f to midColor,
                0.68f to lowColor,
                1.00f to endColor,
            ),
            start = Offset(24f * scale, 12f * scale),
            end = Offset(82f * scale, 90f * scale),
        )
    }

    fun DrawScope.drawAimobixMark(
        fillAlpha: Float = 1f,
        glowIntensity: Float = 0.55f,
        connectedBlend: Float = 0f,
        drawRim: Boolean = true,
    ) {
        val minDim = size.minDimension
        val scale = minDim / 100f
        val offsetX = (size.width - minDim) / 2f
        val offsetY = (size.height - minDim) / 2f
        val full = buildFullPath(scale)
        val brush = logoBrush(scale, connectedBlend)

        withTransform({ translate(left = offsetX, top = offsetY) }) {
            // Soft outer neon ember halo
            if (glowIntensity > 0f) {
                drawPath(
                    path = full,
                    color = AimobixColors.FlameOrange.copy(alpha = 0.14f * glowIntensity * fillAlpha),
                    style = Stroke(width = 14f * scale),
                )
                drawPath(
                    path = full,
                    color = AimobixColors.AmberMid.copy(alpha = 0.22f * glowIntensity * fillAlpha),
                    style = Stroke(width = 6f * scale),
                )
            }

            // Crisp primary gradient fill
            drawPath(
                path = full,
                brush = brush,
                alpha = fillAlpha,
            )

            // Subtle warm golden inner specular rim matching the luminous edge in the brand mark
            if (drawRim) {
                drawPath(
                    path = full,
                    brush = Brush.linearGradient(
                        colors = listOf(
                            AimobixColors.AmberGold.copy(alpha = 0.75f * fillAlpha),
                            AimobixColors.EmberRed.copy(alpha = 0.20f * fillAlpha),
                        ),
                        start = Offset(18f * scale, 15f * scale),
                        end = Offset(88f * scale, 88f * scale),
                    ),
                    style = Stroke(width = 1.4f * scale),
                )
            }
        }
    }

    private fun lerpColor(start: Color, stop: Color, fraction: Float): Color {
        val f = fraction.coerceIn(0f, 1f)
        return Color(
            red = start.red + (stop.red - start.red) * f,
            green = start.green + (stop.green - start.green) * f,
            blue = start.blue + (stop.blue - start.blue) * f,
            alpha = start.alpha + (stop.alpha - start.alpha) * f,
        )
    }
}
