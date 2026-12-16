package io.aimobix.vpn.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.ui.theme.AimobixColors
import io.aimobix.vpn.ui.theme.AimobixThemePalette
import io.aimobix.vpn.ui.theme.AimobixThemePalettes

/**
 * Theme preset grid + Custom button inside the Settings Theme accordion.
 * Each swatch renders a live miniature Aimobix launcher icon preview (`A` monogram on radial glow).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ThemePresetPickerGrid(
    activeThemeId: String,
    customPalette: AimobixThemePalette,
    language: AppLanguage,
    onSelectPreset: (AimobixThemePalette) -> Unit,
    onOpenCustomPicker: () -> Unit,
) {
    val isFa = language == AppLanguage.FA
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AimobixThemePalettes.Presets.forEach { preset ->
            val selected = activeThemeId == preset.id
            ThemeMiniIconCard(
                palette = preset,
                label = if (isFa) preset.nameFa else preset.nameEn,
                selected = selected,
                onClick = { onSelectPreset(preset) },
            )
        }
        val customSelected = activeThemeId == "custom"
        ThemeMiniIconCard(
            palette = customPalette,
            label = if (isFa) "سفارشی +" else "Custom +",
            selected = customSelected,
            isCustomBadge = true,
            onClick = onOpenCustomPicker,
        )
    }
}

@Composable
private fun ThemeMiniIconCard(
    palette: AimobixThemePalette,
    label: String,
    selected: Boolean,
    isCustomBadge: Boolean = false,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) palette.primary.copy(alpha = 0.16f)
                else Color.White.copy(alpha = 0.04f)
            )
            .border(
                width = if (selected) 1.3.dp else 0.7.dp,
                color = if (selected) palette.bright.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.12f),
                shape = RoundedCornerShape(16.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Miniature launcher icon preview!
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(
                    Brush.radialGradient(
                        colors = listOf(palette.ambientGlow, Color(0xFF050507)),
                    )
                )
                .border(
                    0.8.dp,
                    if (isCustomBadge) palette.bright.copy(alpha = 0.65f) else palette.primary.copy(alpha = 0.45f),
                    RoundedCornerShape(12.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.size(24.dp)) {
                val fill = Brush.linearGradient(
                    colors = listOf(palette.bright, palette.mid, palette.primary, palette.deep),
                    start = Offset(0f, 0f),
                    end = Offset(size.width, size.height),
                )
                val path = androidx.compose.ui.graphics.Path().apply {
                    addPath(AimobixLogoVector.unitFullPath)
                    val sx = size.width / 100f
                    val sy = size.height / 100f
                    val m = androidx.compose.ui.graphics.Matrix()
                    m.scale(sx, sy)
                    transform(m)
                }
                drawPath(path = path, brush = fill)
            }
        }
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) palette.bright else AimobixColors.TextSecondary,
            maxLines = 1,
        )
    }
}

/**
 * Interactive full-spectrum HSV Color Studio supporting both Monochrome (`تک‌رنگ`)
 * and Dual-Tone (`دورنگ`) custom themes with live launcher icon + pill preview.
 */
@Composable
fun CustomThemePickerOverlay(
    visible: Boolean,
    initialMono: Boolean,
    initialPrimaryArgb: Int,
    initialSecondaryArgb: Int,
    language: AppLanguage,
    onApply: (isMono: Boolean, primaryArgb: Int, secondaryArgb: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val isFa = language == AppLanguage.FA
    var isMono by remember(visible) { mutableStateOf(initialMono) }
    var editingSlot by remember(visible) { mutableIntStateOf(0) } // 0=primary, 1=secondary

    val hsv1 = remember(visible) {
        FloatArray(3).also { android.graphics.Color.colorToHSV(initialPrimaryArgb, it) }
    }
    val hsv2 = remember(visible) {
        FloatArray(3).also { android.graphics.Color.colorToHSV(initialSecondaryArgb, it) }
    }

    var hue1 by remember(visible) { mutableFloatStateOf(hsv1[0]) }
    var sat1 by remember(visible) { mutableFloatStateOf(hsv1[1].coerceAtLeast(0.05f)) }
    var val1 by remember(visible) { mutableFloatStateOf(hsv1[2].coerceAtLeast(0.25f)) }

    var hue2 by remember(visible) { mutableFloatStateOf(hsv2[0]) }
    var sat2 by remember(visible) { mutableFloatStateOf(hsv2[1].coerceAtLeast(0.05f)) }
    var val2 by remember(visible) { mutableFloatStateOf(hsv2[2].coerceAtLeast(0.25f)) }

    val color1 = Color(android.graphics.Color.HSVToColor(floatArrayOf(hue1, sat1, val1)))
    val color2 = Color(android.graphics.Color.HSVToColor(floatArrayOf(hue2, sat2, val2)))
    val preview = AimobixThemePalettes.buildCustom(isMono, color1, color2)

    val activeHue = if (editingSlot == 0 || isMono) hue1 else hue2
    val activeSat = if (editingSlot == 0 || isMono) sat1 else sat2
    val activeVal = if (editingSlot == 0 || isMono) val1 else val2

    fun updateActiveHsv(h: Float = activeHue, s: Float = activeSat, v: Float = activeVal) {
        if (editingSlot == 0 || isMono) {
            hue1 = h; sat1 = s; val1 = v
        } else {
            hue2 = h; sat2 = s; val2 = v
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.zIndex(74f),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.78f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .glassSurface(
                        shape = RoundedCornerShape(26.dp),
                        topAlpha = 0.16f,
                        bottomAlpha = 0.08f,
                        borderTopAlpha = 0.45f,
                        borderBottomAlpha = 0.16f,
                        accentTint = preview.primary,
                        borderWidth = 1.dp,
                        tintColor = Color(0xFF0C0D14),
                        tintAlpha = 0.96f,
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isFa) "استودیو رنگ سفارشی" else "Custom Color Studio",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.TextPrimary,
                    )
                    ThemeMiniIconCard(
                        palette = preview,
                        label = if (isMono) (if (isFa) "تک‌رنگ" else "Mono") else (if (isFa) "دورنگ" else "Dual"),
                        selected = true,
                        onClick = {},
                    )
                }

                // Mode toggle: Mono vs Dual-tone
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ModePill(
                        label = if (isFa) "تک‌رنگ" else "Monochrome",
                        selected = isMono,
                        accent = preview.primary,
                        onClick = { isMono = true; editingSlot = 0 },
                        modifier = Modifier.weight(1f),
                    )
                    ModePill(
                        label = if (isFa) "دورنگ" else "Dual-Tone",
                        selected = !isMono,
                        accent = preview.primary,
                        onClick = { isMono = false },
                        modifier = Modifier.weight(1f),
                    )
                }

                if (!isMono) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ColorSlotButton(
                            label = if (isFa) "رنگ ۱" else "Color 1",
                            color = color1,
                            selected = editingSlot == 0,
                            onClick = { editingSlot = 0 },
                            modifier = Modifier.weight(1f),
                        )
                        ColorSlotButton(
                            label = if (isFa) "رنگ ۲" else "Color 2",
                            color = color2,
                            selected = editingSlot == 1,
                            onClick = { editingSlot = 1 },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                // 2D Saturation/Value interactive drag pad
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(152.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .border(0.9.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(16.dp))
                        .pointerInput(editingSlot, isMono, activeHue) {
                            detectTapGestures { pos ->
                                updateActiveHsv(
                                    s = (pos.x / size.width).coerceIn(0f, 1f),
                                    v = (1f - pos.y / size.height).coerceIn(0.15f, 1f),
                                )
                            }
                        }
                        .pointerInput(editingSlot, isMono, activeHue) {
                            detectDragGestures { change, _ ->
                                change.consume()
                                updateActiveHsv(
                                    s = (change.position.x / size.width).coerceIn(0f, 1f),
                                    v = (1f - change.position.y / size.height).coerceIn(0.15f, 1f),
                                )
                            }
                        },
                ) {
                    val pureHue = Color(android.graphics.Color.HSVToColor(floatArrayOf(activeHue, 1f, 1f)))
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawRect(brush = Brush.horizontalGradient(colors = listOf(Color.White, pureHue)))
                        drawRect(brush = Brush.verticalGradient(colors = listOf(Color.Transparent, Color.Black)))
                        val cx = activeSat * size.width
                        val cy = (1f - activeVal) * size.height
                        drawCircle(Color.White, radius = 9.dp.toPx(), center = Offset(cx, cy), style = Stroke(2.2.dp.toPx()))
                        drawCircle(Color.Black.copy(alpha = 0.6f), radius = 10.5.dp.toPx(), center = Offset(cx, cy), style = Stroke(1.dp.toPx()))
                    }
                }

                // Rainbow Hue drag bar
                val rainbow = remember {
                    List(13) { i -> Color(android.graphics.Color.HSVToColor(floatArrayOf(i * 30f, 1f, 1f))) }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(28.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .border(0.9.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(percent = 50))
                        .pointerInput(editingSlot, isMono) {
                            detectTapGestures { pos ->
                                updateActiveHsv(h = ((pos.x / size.width) * 360f).coerceIn(0f, 359.9f))
                            }
                        }
                        .pointerInput(editingSlot, isMono) {
                            detectDragGestures { change, _ ->
                                change.consume()
                                updateActiveHsv(h = ((change.position.x / size.width) * 360f).coerceIn(0f, 359.9f))
                            }
                        },
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawRoundRect(
                            brush = Brush.horizontalGradient(colors = rainbow),
                            cornerRadius = CornerRadius(size.height / 2f),
                        )
                        val hx = (activeHue / 360f) * size.width
                        drawCircle(Color.White, radius = 10.dp.toPx(), center = Offset(hx, size.height / 2f), style = Stroke(2.5.dp.toPx()))
                    }
                }

                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    val activeColor = if (editingSlot == 0 || isMono) color1 else color2
                    Text(
                        text = "#%06X".format(activeColor.toArgb() and 0xFFFFFF),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = AimobixColors.TextSecondary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White.copy(alpha = 0.08f))
                            .clickable(onClick = onDismiss)
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (isFa) "انصراف" else "Cancel",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextSecondary,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1.4f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                Brush.linearGradient(colors = listOf(preview.mid, preview.primary, preview.deep))
                            )
                            .clickable { onApply(isMono, color1.toArgb(), color2.toArgb()) }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (isFa) "اعمال رنگ" else "Apply Color",
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ModePill(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.05f))
            .border(0.9.dp, if (selected) accent else Color.White.copy(alpha = 0.14f), RoundedCornerShape(percent = 50))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) Color.White else AimobixColors.TextSecondary,
        )
    }
}

@Composable
private fun ColorSlotButton(
    label: String,
    color: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) color.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.04f))
            .border(1.dp, if (selected) color else Color.White.copy(alpha = 0.12f), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(16.dp)
                .clip(CircleShape)
                .background(color)
                .border(0.8.dp, Color.White.copy(alpha = 0.65f), CircleShape),
        )
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = AimobixColors.TextPrimary,
        )
    }
}

/**
 * Prompts the user immediately after choosing a Theme whether to close the app right away
 * (so the launcher icon + cold splash refresh cleanly) or apply it later.
 */
@Composable
fun ThemeRestartConfirmOverlay(
    visible: Boolean,
    palette: AimobixThemePalette,
    language: AppLanguage,
    onCloseAppNow: () -> Unit,
    onLater: () -> Unit,
) {
    val isFa = language == AppLanguage.FA
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.zIndex(78f),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.74f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onLater,
                ),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedVisibility(
                visible = visible,
                enter = scaleIn(initialScale = 0.92f) + fadeIn(),
                exit = scaleOut(targetScale = 0.94f) + fadeOut(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .glassSurface(
                            shape = RoundedCornerShape(24.dp),
                            topAlpha = 0.18f,
                            bottomAlpha = 0.08f,
                            borderTopAlpha = 0.45f,
                            borderBottomAlpha = 0.16f,
                            accentTint = palette.primary,
                            borderWidth = 1.dp,
                            tintColor = Color(0xFF0E1017),
                            tintAlpha = 0.96f,
                        )
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = if (isFa) "اعمال کامل تم جدید" else "Apply New Theme",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.bright,
                    )
                    Text(
                        text = if (isFa) {
                            "برای تغییر کامل رنگ برنامه، انیمیشن‌ها و آیکون بیرون برنامه، می‌خواهید برنامه الان بسته شود یا بعداً اعمال شود؟"
                        } else {
                            "Close the app now to apply the new launcher icon and theme completely, or apply it later?"
                        },
                        fontSize = 13.sp,
                        color = AimobixColors.TextSecondary,
                        textAlign = TextAlign.Center,
                        lineHeight = 19.sp,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.White.copy(alpha = 0.08f))
                                .clickable(onClick = onLater)
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (isFa) "بعداً" else "Later",
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.TextPrimary,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1.3f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    Brush.linearGradient(colors = listOf(palette.mid, palette.primary, palette.deep))
                                )
                                .clickable(onClick = onCloseAppNow)
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (isFa) "بستن برنامه" else "Close App",
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                            )
                        }
                    }
                }
            }
        }
    }
}
