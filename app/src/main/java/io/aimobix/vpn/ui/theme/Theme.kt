package io.aimobix.vpn.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.model.AppSettings

/**
 * Curated & custom dynamic theme palette applied globally across:
 *  - Splash screen & canonical vector "A" logo
 *  - Home wordmark, connect medallion, ripples, telemetry chart & active pills
 *  - Bottom dock liquid-glass lens, center "A" orb & iris opening animation
 *  - Settings accordions, switches, chips, borders & ambient background orbs
 *  - Android launcher icon (`<activity-alias>`) outside the app!
 */
data class AimobixThemePalette(
    val id: String,
    val nameFa: String,
    val nameEn: String,
    val bright: Color,
    val mid: Color,
    val primary: Color,
    val deep: Color,
    val ambientGlow: Color,
    val wordmarkHighlight: Color,
    val iconKey: String,
    val isMono: Boolean = false,
)

object AimobixThemePalettes {
    val Amber = AimobixThemePalette(
        id = "amber",
        nameFa = "طلایی آتشین",
        nameEn = "Amber Gold",
        bright = Color(0xFFFFE047),
        mid = Color(0xFFFFA90B),
        primary = Color(0xFFFF6D00),
        deep = Color(0xFFF83902),
        ambientGlow = Color(0xFF291204),
        wordmarkHighlight = Color(0xFFFFEAB0),
        iconKey = "amber",
    )

    val Emerald = AimobixThemePalette(
        id = "emerald",
        nameFa = "زمردی",
        nameEn = "Emerald Mint",
        bright = Color(0xFF6EE7B7),
        mid = Color(0xFF34D399),
        primary = Color(0xFF10B981),
        deep = Color(0xFF047857),
        ambientGlow = Color(0xFF042219),
        wordmarkHighlight = Color(0xFFD1FAE5),
        iconKey = "emerald",
    )

    val Ocean = AimobixThemePalette(
        id = "ocean",
        nameFa = "اقیانوسی",
        nameEn = "Ocean Cyan",
        bright = Color(0xFF7DD3FC),
        mid = Color(0xFF38BDF8),
        primary = Color(0xFF0EA5E9),
        deep = Color(0xFF2563EB),
        ambientGlow = Color(0xFF05182B),
        wordmarkHighlight = Color(0xFFE0F2FE),
        iconKey = "ocean",
    )

    val Violet = AimobixThemePalette(
        id = "violet",
        nameFa = "بنفش سلطنتی",
        nameEn = "Royal Violet",
        bright = Color(0xFFE9D5FF),
        mid = Color(0xFFC084FC),
        primary = Color(0xFF8B5CF6),
        deep = Color(0xFF6D28D9),
        ambientGlow = Color(0xFF1B0C33),
        wordmarkHighlight = Color(0xFFF3E8FF),
        iconKey = "violet",
    )

    val Rose = AimobixThemePalette(
        id = "rose",
        nameFa = "یاقوتی",
        nameEn = "Crimson Rose",
        bright = Color(0xFFFECDD3),
        mid = Color(0xFFFB7185),
        primary = Color(0xFFF43F5E),
        deep = Color(0xFFBE123C),
        ambientGlow = Color(0xFF2A0913),
        wordmarkHighlight = Color(0xFFFFE4E6),
        iconKey = "rose",
    )

    val Sunset = AimobixThemePalette(
        id = "sunset",
        nameFa = "غروب نئون",
        nameEn = "Sunset Coral",
        bright = Color(0xFFFDE047),
        mid = Color(0xFFFB923C),
        primary = Color(0xFFF43F5E),
        deep = Color(0xFFDB2777),
        ambientGlow = Color(0xFF2B0E1D),
        wordmarkHighlight = Color(0xFFFFE4E6),
        iconKey = "sunset",
    )

    val Mono = AimobixThemePalette(
        id = "mono",
        nameFa = "پلاتینی (تک‌رنگ)",
        nameEn = "Platinum Mono",
        bright = Color(0xFFFFFFFF),
        mid = Color(0xFFE2E8F0),
        primary = Color(0xFF94A3B8),
        deep = Color(0xFF475569),
        ambientGlow = Color(0xFF141820),
        wordmarkHighlight = Color(0xFFF1F5F9),
        iconKey = "mono",
        isMono = true,
    )

    val Presets: List<AimobixThemePalette> = listOf(Amber, Emerald, Ocean, Violet, Rose, Sunset, Mono)

    fun buildCustom(isMono: Boolean, primaryColor: Color, secondaryColor: Color): AimobixThemePalette {
        // Exact user-selected colors — zero unwanted shifting, tinting, or washing out!
        val c1 = primaryColor
        val c2 = if (isMono) primaryColor else secondaryColor
        val mid = if (isMono) c1 else lerpColor(c1, c2, 0.50f)
        val ambient = darken(mid, 0.16f)
        val iconKey = nearestIconKey(c1, isMono)
        return AimobixThemePalette(
            id = "custom",
            nameFa = "سفارشی",
            nameEn = "Custom",
            bright = c1,
            mid = mid,
            primary = c1,
            deep = c2,
            ambientGlow = ambient,
            wordmarkHighlight = c1,
            iconKey = iconKey,
            isMono = isMono,
        )
    }

    fun resolve(settings: AppSettings): AimobixThemePalette {
        if (settings.themeId == "custom") {
            return buildCustom(
                isMono = settings.customThemeMono,
                primaryColor = Color(settings.customThemePrimaryArgb),
                secondaryColor = Color(settings.customThemeSecondaryArgb),
            )
        }
        return Presets.firstOrNull { it.id == settings.themeId } ?: Amber
    }

    /**
     * Picks the closest matching launcher icon alias for any custom HSV color.
     *
     * Custom colors resolve against the dense 15° hue grid (`hue000`..`hue345`) so the
     * launcher icon always lands within 7.5° of the user's exact chosen hue — never a
     * jarringly different color family (the old 6-anchor map sent e.g. yellow-green to
     * the orange icon, which felt random). Desaturated / monochrome picks use `mono`.
     */
    fun nearestIconKey(color: Color, isMono: Boolean): String {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(color.toArgb(), hsv)
        val hue = hsv[0]
        val sat = hsv[1]
        if (isMono || sat < 0.08f) return "mono"
        // Round to the nearest 15° grid step (circular: 357° -> 000°, 352° -> 345°).
        // Locale.ROOT is CRITICAL: on Persian/Arabic system locales the default format()
        // would emit localized digits ("hue۲۴۰") which never matches the manifest
        // component names (ASCII) — silently falling back to the amber alias.
        val grid = (Math.round(hue / 15f) * 15) % 360
        return "hue%03d".format(java.util.Locale.ROOT, grid)
    }

    fun lighten(color: Color, amount: Float): Color {
        val t = amount.coerceIn(0f, 1f)
        return Color(
            red = color.red + (1f - color.red) * t,
            green = color.green + (1f - color.green) * t,
            blue = color.blue + (1f - color.blue) * t,
            alpha = 1f,
        )
    }

    fun darken(color: Color, factor: Float): Color {
        val f = factor.coerceIn(0f, 1f)
        return Color(
            red = color.red * f,
            green = color.green * f,
            blue = color.blue * f,
            alpha = 1f,
        )
    }

    fun lerpColor(a: Color, b: Color, t: Float): Color {
        val f = t.coerceIn(0f, 1f)
        return Color(
            red = a.red + (b.red - a.red) * f,
            green = a.green + (b.green - a.green) * f,
            blue = a.blue + (b.blue - a.blue) * f,
            alpha = 1f,
        )
    }
}

/**
 * Live Compose-observable color palette. Changing [applyPalette] instantly recolors
 * every component, logo, splash, animation, button, border, chart, and glass highlight.
 */
object AimobixColors {
    val Obsidian = Color(0xFF050507)
    val DeepSurface = Color(0xFF0B0B10)
    val CardSurface = Color(0xFF121219)
    val GlassSurface = Color(0xCC14141D)
    val BorderSubtle = Color(0xFF232330)

    var AmberGold by mutableStateOf(AimobixThemePalettes.Amber.bright)
        private set
    var AmberMid by mutableStateOf(AimobixThemePalettes.Amber.mid)
        private set
    var FlameOrange by mutableStateOf(AimobixThemePalettes.Amber.primary)
        private set
    var EmberRed by mutableStateOf(AimobixThemePalettes.Amber.deep)
        private set
    var AmbientGlow by mutableStateOf(AimobixThemePalettes.Amber.ambientGlow)
        private set
    var WordmarkHighlight by mutableStateOf(AimobixThemePalettes.Amber.wordmarkHighlight)
        private set
    var BorderGlow by mutableStateOf(AimobixThemePalettes.Amber.primary.copy(alpha = 0.34f))
        private set
    var OnPrimary by mutableStateOf(Color(0xFF07080C))
        private set
    var ActivePalette by mutableStateOf(AimobixThemePalettes.Amber)
        private set

    val ConnectedGreen = Color(0xFF34D399)
    val ErrorRed = Color(0xFFFF5A5F)

    val TextPrimary = Color(0xFFF7F7FA)
    val TextSecondary = Color(0xFF9C9CAD)
    val TextMuted = Color(0xFF666678)

    fun applyPalette(palette: AimobixThemePalette) {
        ActivePalette = palette
        AmberGold = palette.bright
        AmberMid = palette.mid
        FlameOrange = palette.primary
        EmberRed = palette.deep
        AmbientGlow = palette.ambientGlow
        WordmarkHighlight = palette.wordmarkHighlight
        BorderGlow = palette.primary.copy(alpha = 0.34f)
        OnPrimary = contrastOn(palette.primary)
    }

    fun contrastOn(background: Color): Color =
        if (background.luminance() > 0.45f) Color(0xFF07080C) else Color.White
}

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
fun AimobixTheme(
    palette: AimobixThemePalette = AimobixColors.ActivePalette,
    content: @Composable () -> Unit,
) {
    AimobixColors.applyPalette(palette)
    val onPrimary = if (palette.primary.luminance() > 0.5f) Color(0xFF0A0A0E) else Color(0xFFFFFFFF)
    val scheme = darkColorScheme(
        primary = palette.primary,
        onPrimary = onPrimary,
        secondary = palette.mid,
        background = AimobixColors.Obsidian,
        onBackground = AimobixColors.TextPrimary,
        surface = AimobixColors.CardSurface,
        onSurface = AimobixColors.TextPrimary,
        surfaceVariant = AimobixColors.DeepSurface,
        onSurfaceVariant = AimobixColors.TextSecondary,
        outline = AimobixColors.BorderSubtle,
        error = AimobixColors.ErrorRed,
    )
    MaterialTheme(
        colorScheme = scheme,
        typography = AimobixTypography,
        content = content,
    )
}
