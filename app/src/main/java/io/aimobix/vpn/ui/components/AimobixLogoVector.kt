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
 * Canonical pure-vector representation of the Aimobix "A" letterform (viewBox 0..100).
 * All canonical Paths are precomputed once and scaled via GPU matrix transforms so
 * animations allocate ZERO Paths per frame even on low-end Android phones.
 */
object AimobixLogoVector {

    val unitOuterPath: Path by lazy { buildOuterPath(1f) }
    val unitInnerPath: Path by lazy { buildInnerPath(1f) }
    val unitFullPath: Path by lazy {
        Path().apply {
            fillType = PathFillType.EvenOdd
            addPath(unitOuterPath)
            addPath(unitInnerPath)
        }
    }

    fun unitBaseBrush(): Brush {
        val palette = AimobixColors.ActivePalette
        return if (palette.id == "custom") {
            Brush.linearGradient(
                colors = listOf(palette.bright, palette.deep),
                start = Offset(24f, 12f), end = Offset(82f, 90f),
            )
        } else {
            Brush.linearGradient(
                colorStops = arrayOf(
                    0.00f to AimobixColors.AmberGold,
                    0.35f to AimobixColors.AmberMid,
                    0.70f to AimobixColors.FlameOrange,
                    1.00f to AimobixColors.EmberRed,
                ),
                start = Offset(24f, 12f), end = Offset(82f, 90f),
            )
        }
    }

    fun unitRimBrush(): Brush = Brush.linearGradient(
        colors = listOf(
            Color.White.copy(alpha = 0.72f),
            AimobixColors.AmberGold.copy(alpha = 0.85f),
            AimobixColors.FlameOrange.copy(alpha = 0.28f),
        ),
        start = Offset(18f, 12f),
        end = Offset(86f, 88f),
    )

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

        withTransform({
            translate(left = offsetX, top = offsetY)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
        }) {
            if (glowIntensity > 0.01f) {
                val glowColor = if (connectedBlend > 0.5f) {
                    AimobixColors.ConnectedGreen
                } else {
                    AimobixColors.FlameOrange
                }
                drawPath(
                    path = unitFullPath,
                    color = glowColor.copy(alpha = (0.14f * glowIntensity * fillAlpha).coerceIn(0f, 0.45f)),
                    style = Stroke(width = 10f),
                )
            }

            drawPath(
                path = unitFullPath,
                brush = unitBaseBrush(),
                alpha = fillAlpha,
            )

            if (connectedBlend > 0.02f) {
                drawPath(
                    path = unitFullPath,
                    color = AimobixColors.ConnectedGreen.copy(alpha = 0.24f * connectedBlend * fillAlpha),
                )
            }

            if (drawRim) {
                drawPath(
                    path = unitFullPath,
                    brush = unitRimBrush(),
                    alpha = fillAlpha,
                    style = Stroke(width = 1.6f),
                )
            }
        }
    }
}
