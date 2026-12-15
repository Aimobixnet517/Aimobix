package io.aimobix.vpn.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.R
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.EngineManifest
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.launch

/**
 * Interactive frosted-glass bottom popup sheet:
 * - Slides smoothly upward from the bottom dock (via tap on center "A" OR dragging UP!).
 * - Tracks finger downward drag live with spring bounce-back or dismiss.
 * - Hosts the left-origin linear cascading Methods Ribbon inside translucent glass cards.
 */
@Composable
fun MethodsRibbon(
    visible: Boolean,
    methods: List<VpnMethodDescriptor>,
    selectedMethodId: String,
    manifest: EngineManifest,
    coreBundled: Boolean,
    language: AppLanguage,
    copy: AimobixCopy,
    onSelectMethod: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dragOffsetY = remember { Animatable(0f) }
    val dismissThresholdPx = with(density) { 100.dp.toPx() }

    LaunchedEffect(visible) {
        if (visible) dragOffsetY.snapTo(0f)
    }

    // Translucent glass scrim backdrop
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(180)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.50f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        )
    }

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(
            initialOffsetY = { it },
            animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow),
        ) + fadeIn(tween(220)),
        exit = slideOutVertically(
            targetOffsetY = { it },
            animationSpec = tween(220),
        ) + fadeOut(tween(160)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, bottom = 104.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        translationY = dragOffsetY.value.coerceAtLeast(0f)
                    }
                    .glassSurface(
                        shape = RoundedCornerShape(30.dp),
                        topAlpha = 0.16f,
                        bottomAlpha = 0.06f,
                        borderTopAlpha = 0.34f,
                        borderBottomAlpha = 0.10f,
                        accentTint = AimobixColors.AmberMid,
                        borderWidth = 1.dp,
                        tintColor = Color(0xFF100E16),
                        tintAlpha = 0.80f,
                    )
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragEnd = {
                                scope.launch {
                                    if (dragOffsetY.value > dismissThresholdPx) {
                                        onDismiss()
                                    } else {
                                        dragOffsetY.animateTo(
                                            0f,
                                            animationSpec = spring(
                                                dampingRatio = 0.68f,
                                                stiffness = Spring.StiffnessMedium,
                                            ),
                                        )
                                    }
                                }
                            },
                            onDragCancel = {
                                scope.launch {
                                    dragOffsetY.animateTo(0f, spring(dampingRatio = 0.7f))
                                }
                            },
                            onVerticalDrag = { change, dragAmount ->
                                val next = (dragOffsetY.value + dragAmount).coerceAtLeast(0f)
                                change.consume()
                                scope.launch { dragOffsetY.snapTo(next) }
                            },
                        )
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(horizontal = 18.dp, vertical = 14.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                // Top frosted drag handle
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 12.dp)
                        .width(42.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.30f)),
                )

                // Popup sheet header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = copy.methodsTitle,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = AimobixColors.TextPrimary,
                        )
                        Text(
                            text = copy.methodsSubtitle,
                            fontSize = 11.sp,
                            color = AimobixColors.TextSecondary,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.08f))
                            .border(0.8.dp, Color.White.copy(alpha = 0.16f), CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_ui_close),
                            contentDescription = copy.close,
                            tint = AimobixColors.TextPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Keep the left-origin downward linear Methods Ribbon layout inside the glass sheet
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        methods.forEach { method ->
                            val isSelected = method.id == selectedMethodId
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.width(20.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(11.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (isSelected) AimobixColors.AmberMid else Color.White.copy(alpha = 0.2f)
                                            )
                                            .border(
                                                width = if (isSelected) 1.6.dp else 1.dp,
                                                color = if (isSelected) AimobixColors.AmberGold else Color.Transparent,
                                                shape = CircleShape,
                                            ),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .width(2.dp)
                                            .height(64.dp)
                                            .background(
                                                Brush.verticalGradient(
                                                    colors = listOf(
                                                        AimobixColors.FlameOrange.copy(alpha = 0.72f),
                                                        Color.White.copy(alpha = 0.10f),
                                                    )
                                                )
                                            ),
                                    )
                                }

                                Spacer(modifier = Modifier.width(10.dp))

                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .glassSurface(
                                            shape = RoundedCornerShape(18.dp),
                                            topAlpha = if (isSelected) 0.16f else 0.08f,
                                            bottomAlpha = if (isSelected) 0.07f else 0.03f,
                                            borderTopAlpha = if (isSelected) 0.42f else 0.18f,
                                            accentTint = if (isSelected) AimobixColors.AmberGold else Color.White,
                                            tintColor = if (isSelected) Color(0xFF281405) else Color(0xFF14131B),
                                            tintAlpha = 0.56f,
                                        )
                                        .clickable {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onSelectMethod(method.id)
                                        }
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Box(
                                                modifier = Modifier
                                                    .size(28.dp)
                                                    .clip(CircleShape)
                                                    .background(AimobixColors.FlameOrange.copy(alpha = 0.22f)),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_ui_flare),
                                                    contentDescription = null,
                                                    tint = AimobixColors.AmberGold,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                            Spacer(modifier = Modifier.width(10.dp))
                                            Text(
                                                text = if (language == AppLanguage.FA) {
                                                    "${method.nameEn} • ${method.nameFa}"
                                                } else {
                                                    method.nameEn
                                                },
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = AimobixColors.TextPrimary,
                                            )
                                        }
                                        if (isSelected) {
                                            Box(
                                                modifier = Modifier
                                                    .size(22.dp)
                                                    .clip(CircleShape)
                                                    .background(AimobixColors.AmberMid),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_ui_check),
                                                    contentDescription = copy.active,
                                                    tint = Color.Black,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                            }
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(6.dp))

                                    Text(
                                        text = if (language == AppLanguage.FA) method.subtitleFa else method.subtitleEn,
                                        fontSize = 11.sp,
                                        color = AimobixColors.TextSecondary,
                                    )

                                    Spacer(modifier = Modifier.height(6.dp))

                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        GlassMiniChip(
                                            text = method.engineTag,
                                            accent = AimobixColors.AmberMid,
                                        )
                                        if (manifest.upstreamReleaseTag.isNotBlank()) {
                                            GlassMiniChip(
                                                text = manifest.upstreamReleaseTag,
                                                accent = if (coreBundled) AimobixColors.ConnectedGreen else AimobixColors.TextMuted,
                                                mono = true,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Future extensible slot
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier.width(20.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape),
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .glassSurface(
                                        shape = RoundedCornerShape(16.dp),
                                        topAlpha = 0.06f,
                                        bottomAlpha = 0.02f,
                                        borderTopAlpha = 0.14f,
                                        borderBottomAlpha = 0.05f,
                                        tintAlpha = 0.35f,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ui_add),
                                    contentDescription = null,
                                    tint = AimobixColors.TextMuted,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = copy.methodsFutureSlot,
                                    fontSize = 11.sp,
                                    color = AimobixColors.TextMuted,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GlassMiniChip(
    text: String,
    accent: Color,
    mono: Boolean = false,
) {
    Text(
        text = text,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
        fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
        color = accent,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(accent.copy(alpha = 0.14f))
            .border(0.6.dp, accent.copy(alpha = 0.30f), RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}
