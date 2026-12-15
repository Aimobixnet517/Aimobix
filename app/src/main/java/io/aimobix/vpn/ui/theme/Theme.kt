package io.aimobix.vpn.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object AimobixColors {
    val Obsidian = Color(0xFF050507)
    val DeepSurface = Color(0xFF0B0B10)
    val CardSurface = Color(0xFF121219)
    val GlassSurface = Color(0xCC14141D)
    val BorderSubtle = Color(0xFF232330)
    val BorderGlow = Color(0x55FF8A00)

    // Exact colors sampled from the Aimobix A logo
    val AmberGold = Color(0xFFFFE047)
    val AmberMid = Color(0xFFFFA90B)
    val FlameOrange = Color(0xFFFF6D00)
    val EmberRed = Color(0xFFF83902)

    val ConnectedGreen = Color(0xFF34D399)
    val ErrorRed = Color(0xFFFF5A5F)

    val TextPrimary = Color(0xFFF7F7FA)
    val TextSecondary = Color(0xFF9C9CAD)
    val TextMuted = Color(0xFF666678)
}

private val AimobixDarkScheme = darkColorScheme(
    primary = AimobixColors.FlameOrange,
    onPrimary = Color(0xFF140700),
    secondary = AimobixColors.AmberMid,
    background = AimobixColors.Obsidian,
    onBackground = AimobixColors.TextPrimary,
    surface = AimobixColors.CardSurface,
    onSurface = AimobixColors.TextPrimary,
    surfaceVariant = AimobixColors.DeepSurface,
    onSurfaceVariant = AimobixColors.TextSecondary,
    outline = AimobixColors.BorderSubtle,
    error = AimobixColors.ErrorRed,
)

private val AimobixTypography = Typography(
    headlineLarge = TextStyle(
        fontSize = 30.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.6).sp,
        color = AimobixColors.TextPrimary,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
        color = AimobixColors.TextPrimary,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 20.sp,
        color = AimobixColors.TextSecondary,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.4.sp,
        color = AimobixColors.TextSecondary,
    ),
    labelSmall = TextStyle(
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.8.sp,
        color = AimobixColors.TextMuted,
    ),
)

@Composable
fun AimobixTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AimobixDarkScheme,
        typography = AimobixTypography,
        content = content,
    )
}
