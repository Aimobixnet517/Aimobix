package io.aimobix.vpn.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.model.AppScreen
import io.aimobix.vpn.ui.components.AimobixLogoVector.drawAimobixMark
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * iPhone-style Liquid Glass floating bottom dock:
 *  - Features a glossy, translucent **rounded glass lens capsule** that physically **slides
 *    right underneath your finger** as you drag horizontally across `Home` <-> `Settings`.
 *  - Expands slightly with a crisp specular rim and chromatic top sheen while pressed/dragged,
 *    giving tactile haptic ticks as it crosses each destination before snapping smoothly.
 */
@Composable
fun CircularBottomDock(
    currentScreen: AppScreen,
    methodsOpen: Boolean,
    copy: AimobixCopy,
    onHomeClick: () -> Unit,
    onCenterAClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onSwipeUpPopup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    // 0f = Home side, 1f = Settings side (in active layout direction!)
    val targetFrac = if (currentScreen == AppScreen.SETTINGS) 1f else 0f
    val lensFrac = remember { Animatable(targetFrac) }
    var isDragging by remember { mutableStateOf(false) }
    var lastHapticSlot by remember { mutableStateOf(if (currentScreen == AppScreen.SETTINGS) 1 else 0) }

    LaunchedEffect(targetFrac, isDragging) {
        if (!isDragging) {
            lensFrac.animateTo(
                targetFrac,
                animationSpec = spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMediumLow),
            )
            lastHapticSlot = if (targetFrac > 0.5f) 1 else 0
        }
    }

    val lensScaleY by animateFloatAsState(
        targetValue = if (isDragging) 1.09f else 1f,
        animationSpec = spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMedium),
        label = "liquidLensScaleY",
    )
    val lensScaleX by animateFloatAsState(
        targetValue = if (isDragging) 1.06f else 1f,
        animationSpec = spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMedium),
        label = "liquidLensScaleX",
    )
    val centerScale by animateFloatAsState(
        targetValue = if (methodsOpen) 1.12f else 1f,
        animationSpec = spring(dampingRatio = 0.50f, stiffness = Spring.StiffnessMedium),
        label = "centerAScale",
    )
    val dockLift by animateFloatAsState(
        targetValue = if (methodsOpen) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMedium),
        label = "dockLift",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Subtle pill handle for pulling open methods
        Box(
            modifier = Modifier
                .padding(bottom = 8.dp)
                .width(40.dp)
                .height(4.dp)
                .clip(RoundedCornerShape(50))
                .background(Color.White.copy(alpha = if (methodsOpen) 0.50f else 0.26f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onSwipeUpPopup,
                ),
        )

        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(68.dp)
                    .glassSurface(
                        shape = RoundedCornerShape(percent = 50),
                        topAlpha = 0.22f,
                        bottomAlpha = 0.06f,
                        borderTopAlpha = 0.46f,
                        borderBottomAlpha = 0.14f,
                        accentTint = AimobixColors.AmberMid,
                        borderWidth = 1.1.dp,
                        tintColor = Color(0xFF131524),
                        tintAlpha = 0.62f,
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .pointerInput(isRtl) {
                        val travelPx = (size.width - with(density) { 86.dp.toPx() }).coerceAtLeast(1f)
                        detectHorizontalDragGestures(
                            onDragStart = { startOffset ->
                                isDragging = true
                                val normRaw = (startOffset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                val logical = if (isRtl) 1f - normRaw else normRaw
                                scope.launch { lensFrac.snapTo(logical) }
                            },
                            onDragCancel = {
                                isDragging = false
                                scope.launch {
                                    lensFrac.animateTo(
                                        targetFrac,
                                        spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMediumLow),
                                    )
                                }
                            },
                            onDragEnd = {
                                val finalFrac = lensFrac.value
                                isDragging = false
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (finalFrac >= 0.5f) onSettingsClick() else onHomeClick()
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val deltaLogical = (if (isRtl) -dragAmount else dragAmount) / travelPx
                                val next = (lensFrac.value + deltaLogical).coerceIn(0f, 1f)
                                val slot = if (next >= 0.5f) 1 else 0
                                if (slot != lastHapticSlot) {
                                    lastHapticSlot = slot
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                scope.launch { lensFrac.snapTo(next) }
                            },
                        )
                    },
            ) {
                val innerWidthPx = with(density) { maxWidth.toPx() }
                val capsuleWidth = (maxWidth - 78.dp) / 2f
                val capsuleWidthPx = with(density) { capsuleWidth.toPx() }
                val maxTravelPx = (innerWidthPx - capsuleWidthPx).coerceAtLeast(0f)

                // iPhone-style Liquid Glass rounded sliding lens following finger drag directly
                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                x = (lensFrac.value * maxTravelPx).roundToInt(),
                                y = 0,
                            )
                        }
                        .width(capsuleWidth)
                        .fillMaxHeight()
                        .graphicsLayer {
                            scaleX = lensScaleX
                            scaleY = lensScaleY
                            alpha = 1f - dockLift * 0.50f
                        }
                        .clip(RoundedCornerShape(percent = 50))
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = if (isDragging) 0.36f else 0.25f),
                                    AimobixColors.WordmarkHighlight.copy(alpha = if (isDragging) 0.22f else 0.13f),
                                    AimobixColors.FlameOrange.copy(alpha = if (isDragging) 0.24f else 0.14f),
                                )
                            )
                        )
                        .border(
                            width = if (isDragging) 1.25.dp else 0.95.dp,
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = if (isDragging) 0.72f else 0.44f),
                                    Color.White.copy(alpha = 0.14f),
                                    Color(0xFF93C5FD).copy(alpha = if (isDragging) 0.35f else 0.16f),
                                )
                            ),
                            shape = RoundedCornerShape(percent = 50),
                        ),
                ) {
                    // Internal liquid-glass specular sheen
                    Canvas(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = if (isDragging) 0.34f else 0.20f),
                                    Color.Transparent,
                                ),
                                center = Offset(size.width * 0.38f, size.height * 0.18f),
                                radius = size.width * 0.58f,
                            ),
                            radius = size.width * 0.55f,
                            center = Offset(size.width * 0.5f, size.height * 0.25f),
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DockNavItem(
                        isHome = true,
                        label = copy.home,
                        selected = (if (isDragging) lensFrac.value < 0.5f else currentScreen == AppScreen.HOME) && !methodsOpen,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onHomeClick()
                        },
                        modifier = Modifier.width(capsuleWidth),
                    )

                    Spacer(modifier = Modifier.width(74.dp))

                    DockNavItem(
                        isHome = false,
                        label = copy.settings,
                        selected = (if (isDragging) lensFrac.value >= 0.5f else currentScreen == AppScreen.SETTINGS) && !methodsOpen,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSettingsClick()
                        },
                        modifier = Modifier.width(capsuleWidth),
                    )
                }
            }

            // Pixel-perfect centered 3D optical glass "A" orb with kinetic iris opening shockwave!
            val orbBurst = remember { Animatable(1f) }
            val orbBurstDelayed = remember { Animatable(1f) }
            val orbSpin by animateFloatAsState(
                targetValue = if (methodsOpen) 360f else 0f,
                animationSpec = spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessLow),
                label = "orbIrisSpin",
            )

            Box(
                modifier = Modifier.size(62.dp),
                contentAlignment = Alignment.Center,
            ) {
                // Expanding dual iris shockwave rings radiating outward on tap (unclipped)!
                Canvas(modifier = Modifier.size(62.dp).graphicsLayer { clip = false }) {
                    val p1 = orbBurst.value
                    if (p1 < 0.99f) {
                        drawCircle(
                            color = AimobixColors.AmberGold.copy(alpha = (1f - p1) * 0.68f),
                            radius = size.minDimension * (0.48f + p1 * 0.56f),
                            style = Stroke(width = 2.4.dp.toPx() * (1f - p1 * 0.5f)),
                        )
                    }
                    val p2 = orbBurstDelayed.value
                    if (p2 < 0.99f) {
                        drawCircle(
                            color = AimobixColors.FlameOrange.copy(alpha = (1f - p2) * 0.48f),
                            radius = size.minDimension * (0.44f + p2 * 0.72f),
                            style = Stroke(width = 1.8.dp.toPx() * (1f - p2 * 0.5f)),
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(62.dp)
                        .graphicsLayer {
                            scaleX = centerScale
                            scaleY = centerScale
                        }
                        .glassSurface(
                            shape = CircleShape,
                            topAlpha = if (methodsOpen) 0.30f else 0.20f,
                            bottomAlpha = 0.08f,
                            borderTopAlpha = if (methodsOpen) 0.72f else 0.50f,
                            borderBottomAlpha = 0.18f,
                            accentTint = if (methodsOpen) AimobixColors.AmberGold else AimobixColors.FlameOrange,
                            borderWidth = if (methodsOpen) 1.55.dp else 1.2.dp,
                            tintColor = if (methodsOpen) AimobixColors.AmbientGlow else Color(0xFF151420),
                            tintAlpha = 0.80f,
                        )
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            scope.launch {
                                orbBurst.snapTo(0f)
                                orbBurst.animateTo(1f, tween(480))
                            }
                            scope.launch {
                                orbBurstDelayed.snapTo(0f)
                                orbBurstDelayed.animateTo(1f, tween(680))
                            }
                            onCenterAClick()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    // Subtle optical lens sheen + sweeping orbital arc when active
                    Canvas(modifier = Modifier.size(62.dp)) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.24f),
                                    Color.Transparent,
                                ),
                                center = Offset(size.width * 0.50f, size.height * 0.26f),
                                radius = size.width * 0.46f,
                            ),
                            radius = size.width * 0.46f,
                            center = center,
                        )
                        if (dockLift > 0.05f) {
                            drawArc(
                                brush = Brush.sweepGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        AimobixColors.AmberGold.copy(alpha = 0.85f * dockLift),
                                        Color.Transparent,
                                    )
                                ),
                                startAngle = orbSpin - 90f,
                                sweepAngle = 150f,
                                useCenter = false,
                                style = Stroke(width = 2.dp.toPx()),
                            )
                        }
                    }
                    // Optically centered canonical Aimobix "A" (shifts -1dp Y for visual centroid match)
                    Canvas(
                        modifier = Modifier
                            .size(30.dp)
                            .graphicsLayer {
                                translationY = -1.dp.toPx()
                                scaleX = 1f + dockLift * 0.08f
                                scaleY = 1f + dockLift * 0.08f
                            }
                    ) {
                        drawAimobixMark(
                            fillAlpha = 1f,
                            glowIntensity = if (methodsOpen) 0.96f else 0.60f,
                            drawRim = true,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DockNavItem(
    isHome: Boolean,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tint by animateColorAsState(
        targetValue = if (selected) AimobixColors.AmberGold else AimobixColors.TextSecondary,
        animationSpec = tween(200),
        label = "dockTint",
    )

    Column(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(percent = 50))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (isHome) {
            HomeGlassGlyph(selected = selected, size = 22.dp)
        } else {
            SettingsGlassGlyph(selected = selected, size = 22.dp)
        }
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = tint,
        )
    }
}
