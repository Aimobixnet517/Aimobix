package io.aimobix.vpn.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Interactive liquid-glass floating bottom dock with 3D sculpted Home/Settings icons,
 * sliding glowing glass capsule, and an elevated 3D optical glass center "A" trigger
 * that pulls open the single-language Method Selector sheet.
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
    val density = LocalDensity.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    val dragThresholdPx = with(density) { 36.dp.toPx() }
    val swipeUpThresholdPx = with(density) { 30.dp.toPx() }
    var dragX by remember { mutableFloatStateOf(0f) }
    var dragY by remember { mutableFloatStateOf(0f) }

    val centerScale = animateFloatAsState(
        targetValue = if (methodsOpen) 1.12f else 1f,
        animationSpec = spring(dampingRatio = 0.50f, stiffness = Spring.StiffnessMedium),
        label = "centerAScale",
    )
    val dockLift = animateFloatAsState(
        targetValue = if (methodsOpen) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMedium),
        label = "dockLift",
    )

    val tabSlide = animateFloatAsState(
        targetValue = if (currentScreen == AppScreen.SETTINGS) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        label = "dockTabSlide",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 10.dp)
            .pointerInput(currentScreen, isRtl) {
                detectDragGestures(
                    onDragStart = {
                        dragX = 0f
                        dragY = 0f
                    },
                    onDragCancel = {
                        dragX = 0f
                        dragY = 0f
                    },
                    onDragEnd = {
                        if (dragY < -swipeUpThresholdPx && abs(dragY) >= abs(dragX) * 0.8f) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onSwipeUpPopup()
                        } else if (abs(dragX) > dragThresholdPx) {
                            val towardSettings = if (isRtl) dragX < 0f else dragX > 0f
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (towardSettings) onSettingsClick() else onHomeClick()
                        }
                        dragX = 0f
                        dragY = 0f
                    },
                    onDrag = { change, amount ->
                        change.consume()
                        dragX += amount.x
                        dragY += amount.y
                    },
                )
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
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
                        topAlpha = 0.20f,
                        bottomAlpha = 0.06f,
                        borderTopAlpha = 0.44f,
                        borderBottomAlpha = 0.12f,
                        accentTint = AimobixColors.AmberMid,
                        borderWidth = 1.05.dp,
                        tintColor = Color(0xFF131524),
                        tintAlpha = 0.58f,
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                val innerWidthPx = with(density) { maxWidth.toPx() }
                val capsuleWidth = (maxWidth - 78.dp) / 2f
                val capsuleWidthPx = with(density) { capsuleWidth.toPx() }
                val maxTravelPx = (innerWidthPx - capsuleWidthPx).coerceAtLeast(0f)
                val slideFraction = tabSlide.value

                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                x = (slideFraction * maxTravelPx).roundToInt(),
                                y = 0,
                            )
                        }
                        .width(capsuleWidth)
                        .fillMaxHeight()
                        .graphicsLayer {
                            alpha = 1f - dockLift.value * 0.55f
                        }
                        .clip(RoundedCornerShape(percent = 50))
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.20f),
                                    AimobixColors.FlameOrange.copy(alpha = 0.16f),
                                )
                            )
                        )
                        .border(
                            width = 0.9.dp,
                            color = Color.White.copy(alpha = 0.30f),
                            shape = RoundedCornerShape(percent = 50),
                        ),
                )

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
                        selected = currentScreen == AppScreen.HOME && !methodsOpen,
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
                        selected = currentScreen == AppScreen.SETTINGS && !methodsOpen,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSettingsClick()
                        },
                        modifier = Modifier.width(capsuleWidth),
                    )
                }
            }

            // Elevated 3D optical glass center "A" trigger opening Method Selector
            Box(
                modifier = Modifier
                    .offset(y = (-14).dp)
                    .size(64.dp)
                    .graphicsLayer {
                        val s = centerScale.value
                        scaleX = s
                        scaleY = s
                        rotationZ = dockLift.value * 8f
                    }
                    .glassSurface(
                        shape = CircleShape,
                        topAlpha = if (methodsOpen) 0.28f else 0.20f,
                        bottomAlpha = 0.08f,
                        borderTopAlpha = if (methodsOpen) 0.68f else 0.48f,
                        borderBottomAlpha = 0.16f,
                        accentTint = if (methodsOpen) AimobixColors.AmberGold else AimobixColors.FlameOrange,
                        borderWidth = if (methodsOpen) 1.5.dp else 1.15.dp,
                        tintColor = if (methodsOpen) Color(0xFF281204) else Color(0xFF171320),
                        tintAlpha = 0.72f,
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onCenterAClick()
                    },
                contentAlignment = Alignment.Center,
            ) {
                // Curved top specular glaze inside the circular glass trigger
                Canvas(modifier = Modifier.size(64.dp)) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.26f),
                                Color.Transparent,
                            ),
                            center = Offset(size.width * 0.36f, size.height * 0.24f),
                            radius = size.width * 0.48f,
                        ),
                        radius = size.width * 0.44f,
                        center = Offset(size.width * 0.5f, size.height * 0.5f),
                    )
                }
                Canvas(modifier = Modifier.size(32.dp)) {
                    drawAimobixMark(
                        fillAlpha = 1f,
                        glowIntensity = if (methodsOpen) 0.92f else 0.56f,
                        drawRim = true,
                    )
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
        animationSpec = tween(220),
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
