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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.ui.theme.AimobixColors
import io.aimobix.vpn.ui.theme.AimobixThemePalette
import io.aimobix.vpn.ui.theme.AimobixThemePalettes

/**
 * Balanced 4-column × 2-row Theme preset grid (7 presets + Custom = 8 equal cards).
 * Each swatch renders a crisp miniature Aimobix launcher icon preview (`A` monogram on radial glow).
 */
@Composable
fun ThemePresetPickerGrid(
    activeThemeId: String,
    customPalette: AimobixThemePalette,
    language: AppLanguage,
    stagedPalette: AimobixThemePalette?,
    onStagePreset: (AimobixThemePalette) -> Unit,
    onConfirmStagedPreset: (AimobixThemePalette) -> Unit,
    onOpenCustomPicker: () -> Unit,
) {
    val isFa = language == AppLanguage.FA
    val allItems = remember(customPalette, isFa, activeThemeId) {
        AimobixThemePalettes.Presets.map { p ->
            Triple(p, if (isFa) p.nameFa else p.nameEn, false)
        } + Triple(customPalette, if (isFa) "سفارشی +" else "Custom +", true)
    }
    val highlightedId = stagedPalette?.id ?: activeThemeId

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        allItems.chunked(4).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowItems.forEach { (palette, label, isCustom) ->
                    val selected = if (isCustom) highlightedId == "custom" else highlightedId == palette.id
                    ThemeMiniIconCard(
                        palette = palette,
                        label = label,
                        selected = selected,
                        isCustomBadge = isCustom,
                        onClick = {
                            if (isCustom) onOpenCustomPicker() else onStagePreset(palette)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat((4 - rowItems.size).coerceAtLeast(0)) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }

        // Inline confirm bar right beside the selected color — tapping Confirm immediately closes app & applies!
        val chosen = stagedPalette
        if (chosen != null) {
            val btnFg = AimobixColors.contrastOn(chosen.mid)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(15.dp))
                    .background(chosen.primary.copy(alpha = 0.14f))
                    .border(0.9.dp, chosen.bright.copy(alpha = 0.45f), RoundedCornerShape(15.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(chosen.bright, chosen.primary, chosen.deep)))
                            .border(0.8.dp, Color.White.copy(alpha = 0.65f), CircleShape),
                    )
                    Text(
                        text = if (isFa) chosen.nameFa else chosen.nameEn,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = chosen.bright,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(11.dp))
                        .background(Brush.linearGradient(listOf(chosen.bright, chosen.mid, chosen.deep)))
                        .clickable { onConfirmStagedPreset(chosen) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (isFa) "تأیید ✓" else "Confirm ✓",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = btnFg,
                    )
                }
            }
        }
    }
}

@Composable
private fun ThemeMiniIconCard(
    palette: AimobixThemePalette,
    label: String,
    selected: Boolean,
    isCustomBadge: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(15.dp))
            .background(
                if (selected) palette.primary.copy(alpha = 0.20f)
                else Color.White.copy(alpha = 0.05f)
            )
            .border(
                width = if (selected) 1.4.dp else 0.75.dp,
                color = if (selected) palette.bright else Color.White.copy(alpha = 0.14f),
                shape = RoundedCornerShape(15.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(
                    Brush.radialGradient(
                        colors = listOf(palette.ambientGlow, Color(0xFF050507)),
                    )
                )
                .border(
                    0.85.dp,
                    if (isCustomBadge) palette.bright.copy(alpha = 0.70f) else palette.primary.copy(alpha = 0.50f),
                    RoundedCornerShape(11.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.size(22.dp)) {
                val fill = Brush.linearGradient(
                    colors = if (palette.id == "custom") listOf(palette.bright, palette.deep)
                             else listOf(palette.bright, palette.mid, palette.primary, palette.deep),
                    start = Offset(0f, 0f),
                    end = Offset(size.width, size.height),
                )
                val path = androidx.compose.ui.graphics.Path().apply {
                    fillType = androidx.compose.ui.graphics.PathFillType.EvenOdd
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
            fontSize = 9.5.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) palette.bright else AimobixColors.TextPrimary.copy(alpha = 0.82f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Precision HSV + exact `#RRGGBB` Hex Color Studio supporting both Monochrome (`تک‌رنگ`)
 * and Dual-Tone (`دورنگ`) custom themes with ZERO color drift.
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
    var editingSlot by remember(visible) { mutableIntStateOf(0) }

    val hsv1 = remember(visible) {
        FloatArray(3).also { android.graphics.Color.colorToHSV(initialPrimaryArgb, it) }
    }
    val hsv2 = remember(visible) {
        FloatArray(3).also { android.graphics.Color.colorToHSV(initialSecondaryArgb, it) }
    }

    var hue1 by remember(visible) { mutableFloatStateOf(hsv1[0]) }
    var sat1 by remember(visible) { mutableFloatStateOf(hsv1[1]) }
    var val1 by remember(visible) { mutableFloatStateOf(hsv1[2].coerceAtLeast(0.08f)) }

    var hue2 by remember(visible) { mutableFloatStateOf(hsv2[0]) }
    var sat2 by remember(visible) { mutableFloatStateOf(hsv2[1]) }
    var val2 by remember(visible) { mutableFloatStateOf(hsv2[2].coerceAtLeast(0.08f)) }

    val color1 = Color(android.graphics.Color.HSVToColor(floatArrayOf(hue1, sat1, val1)))
    val color2 = Color(android.graphics.Color.HSVToColor(floatArrayOf(hue2, sat2, val2)))
    val preview = AimobixThemePalettes.buildCustom(isMono, color1, color2)

    val activeHue = if (editingSlot == 0 || isMono) hue1 else hue2
    val activeSat = if (editingSlot == 0 || isMono) sat1 else sat2
    val activeVal = if (editingSlot == 0 || isMono) val1 else val2
    val activeColor = if (editingSlot == 0 || isMono) color1 else color2

    var hexText by remember(visible, editingSlot, isMono) {
        mutableStateOf("%06X".format(activeColor.toArgb() and 0xFFFFFF))
    }

    LaunchedEffect(activeColor) {
        hexText = "%06X".format(activeColor.toArgb() and 0xFFFFFF)
    }

    fun updateActiveHsv(h: Float = activeHue, s: Float = activeSat, v: Float = activeVal) {
        if (editingSlot == 0 || isMono) {
            hue1 = h; sat1 = s; val1 = v
        } else {
            hue2 = h; sat2 = s; val2 = v
        }
    }

    fun tryApplyHex(raw: String) {
        val cleaned = raw.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }.take(6)
        hexText = cleaned
        if (cleaned.length == 6) {
            runCatching {
                val argb = (0xFF000000L or cleaned.toLong(16)).toInt()
                val arr = FloatArray(3)
                android.graphics.Color.colorToHSV(argb, arr)
                updateActiveHsv(arr[0], arr[1], arr[2].coerceAtLeast(0.08f))
            }
        }
    }

    val applyBtnFg = AimobixColors.contrastOn(preview.mid)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.zIndex(74f),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.80f))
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
                        text = if (isFa) "استودیو رنگ دقیق" else "Exact Color Studio",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.TextPrimary,
                    )
                    ThemeMiniIconCard(
                        palette = preview,
                        label = if (isMono) (if (isFa) "تک‌رنگ" else "Mono") else (if (isFa) "دورنگ" else "Dual"),
                        selected = true,
                        onClick = {},
                        modifier = Modifier.size(width = 74.dp, height = 74.dp),
                    )
                }

                // Mode toggle: Mono vs Dual-tone
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ModePill(
                        label = if (isFa) "تک‌رنگ (دقیق)" else "Monochrome",
                        selected = isMono,
                        accent = preview.primary,
                        onClick = { isMono = true; editingSlot = 0 },
                        modifier = Modifier.weight(1f),
                    )
                    ModePill(
                        label = if (isFa) "دورنگ (دقیق)" else "Dual-Tone",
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

                // 2D Saturation/Value interactive drag pad (full 0..1 saturation & 0.08..1 value!)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(152.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .border(0.9.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(16.dp))
                        .pointerInput(editingSlot, isMono, activeHue) {
                            detectTapGestures { pos ->
                                updateActiveHsv(
                                    s = (pos.x / size.width).coerceIn(0f, 1f),
                                    v = (1f - pos.y / size.height).coerceIn(0.08f, 1f),
                                )
                            }
                        }
                        .pointerInput(editingSlot, isMono, activeHue) {
                            detectDragGestures { change, _ ->
                                change.consume()
                                updateActiveHsv(
                                    s = (change.position.x / size.width).coerceIn(0f, 1f),
                                    v = (1f - change.position.y / size.height).coerceIn(0.08f, 1f),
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
                        drawCircle(Color.Black.copy(alpha = 0.65f), radius = 10.5.dp.toPx(), center = Offset(cx, cy), style = Stroke(1.dp.toPx()))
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
                        .border(0.9.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(percent = 50))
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

                // Direct exact #RRGGBB Hex input + live swatch
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(0.8.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(activeColor)
                                .border(1.dp, Color.White.copy(alpha = 0.75f), CircleShape),
                        )
                        Text("#", fontSize = 14.sp, fontFamily = FontFamily.Monospace, color = AimobixColors.TextSecondary)
                        BasicTextField(
                            value = hexText,
                            onValueChange = { tryApplyHex(it) },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = Color.White,
                                fontSize = 14.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            ),
                            cursorBrush = SolidColor(preview.bright),
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "HEX",
                            fontSize = 10.sp,
                            color = AimobixColors.TextMuted,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1.3f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                Brush.linearGradient(colors = listOf(preview.bright, preview.mid, preview.deep))
                            )
                            .clickable { onApply(isMono, color1.toArgb(), color2.toArgb()) }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (isFa) "تأیید ✓" else "Confirm ✓",
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = applyBtnFg,
                        )
                    }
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
                            color = AimobixColors.TextPrimary,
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
    val fg = if (selected) AimobixColors.contrastOn(accent) else AimobixColors.TextSecondary
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) accent else Color.White.copy(alpha = 0.05f))
            .border(0.9.dp, if (selected) accent else Color.White.copy(alpha = 0.16f), RoundedCornerShape(percent = 50))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = fg,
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
            .background(if (selected) color.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.04f))
            .border(1.1.dp, if (selected) color else Color.White.copy(alpha = 0.14f), RoundedCornerShape(12.dp))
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
                .border(0.9.dp, Color.White.copy(alpha = 0.70f), CircleShape),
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
 * Prompts the user immediately after choosing a Theme:
 *  - **"بستن برنامه" (primary, right in RTL / left in LTR):** applies theme + icon NOW and closes the app cleanly.
 *  - **"بعداً" (secondary):** leaves current UI & icon untouched and waits until the user completely closes & reopens!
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
    val primaryBtnFg = AimobixColors.contrastOn(palette.mid)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.zIndex(78f),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.76f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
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
                            borderTopAlpha = 0.48f,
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
                            "برای اعمال دقیق رنگ، انیمیشن‌ها و آیکون بیرون برنامه:\n«بستن برنامه» الان همه‌چیز را اعمال و برنامه را می‌بندد.\n«بعداً» صبر می‌کند تا خودتان برنامه را کامل ببندید و دوباره باز کنید."
                        } else {
                            "To apply the exact colors, animations, and launcher icon:\n“Close App” applies everything and closes now.\n“Later” waits until you fully close and reopen the app."
                        },
                        fontSize = 12.8.sp,
                        color = AimobixColors.TextSecondary,
                        textAlign = TextAlign.Center,
                        lineHeight = 19.sp,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        // First (START = RIGHT in Persian RTL, LEFT in English LTR): Primary "Close App"
                        Box(
                            modifier = Modifier
                                .weight(1.3f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    Brush.linearGradient(colors = listOf(palette.bright, palette.mid, palette.deep))
                                )
                                .clickable(onClick = onCloseAppNow)
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (isFa) "بستن برنامه" else "Close App",
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryBtnFg,
                            )
                        }
                        // Second (END = LEFT in Persian RTL, RIGHT in English LTR): Secondary "Later"
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.White.copy(alpha = 0.08f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(14.dp))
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
                    }
                }
            }
        }
    }
}
