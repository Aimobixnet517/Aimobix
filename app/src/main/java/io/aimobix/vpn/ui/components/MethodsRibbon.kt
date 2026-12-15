package io.aimobix.vpn.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Flare
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.EngineManifest
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Left-anchored linear cascading Methods Ribbon triggered from the center "A" dock button.
 * Explicitly locked to LTR so methods always originate linearly from the LEFT edge
 * and flow downward like a ribbon strip, even when the rest of the app is Persian RTL.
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

    // Soft scrim backdrop
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(180)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.56f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        )
    }

    // Force left-origin ribbon layout per user specification
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        AnimatedVisibility(
            visible = visible,
            enter = slideInHorizontally(
                initialOffsetX = { -it },
                animationSpec = spring(
                    dampingRatio = 0.78f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ) + fadeIn(tween(220)),
            exit = slideOutHorizontally(
                targetOffsetX = { -it },
                animationSpec = tween(220),
            ) + fadeOut(tween(160)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(top = 68.dp, bottom = 104.dp, start = 14.dp, end = 36.dp),
                contentAlignment = Alignment.TopStart,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 316.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(28.dp))
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color(0xF014141D),
                                    Color(0xEE0B0B11),
                                )
                            )
                        )
                        .border(
                            width = 1.dp,
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    AimobixColors.AmberMid.copy(alpha = 0.45f),
                                    AimobixColors.BorderSubtle,
                                )
                            ),
                            shape = RoundedCornerShape(28.dp),
                        )
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {}, // consume clicks inside ribbon card
                        )
                        .padding(16.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(
                                text = copy.methodsTitle,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = AimobixColors.TextPrimary,
                            )
                            Text(
                                text = copy.methodsSubtitle,
                                fontSize = 11.sp,
                                color = AimobixColors.TextMuted,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.06f))
                                .clickable(onClick = onDismiss),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = copy.close,
                                tint = AimobixColors.TextSecondary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Vertical left rail carrying each method downward linearly
                    methods.forEachIndexed { index, method ->
                        val isSelected = method.id == selectedMethodId
                        val itemAlpha by animateFloatAsState(
                            targetValue = if (visible) 1f else 0f,
                            animationSpec = tween(260, delayMillis = index * 55),
                            label = "ribbonItemAlpha",
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .graphicsLayer { alpha = itemAlpha },
                            verticalAlignment = Alignment.Top,
                        ) {
                            // Left linear ribbon node + flowing rail line
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.width(22.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(12.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isSelected) AimobixColors.AmberMid else AimobixColors.BorderSubtle
                                        )
                                        .border(
                                            width = if (isSelected) 2.dp else 1.dp,
                                            color = if (isSelected) AimobixColors.AmberGold else Color.Transparent,
                                            shape = CircleShape,
                                        ),
                                )
                                Box(
                                    modifier = Modifier
                                        .width(2.dp)
                                        .height(66.dp)
                                        .background(
                                            Brush.verticalGradient(
                                                colors = listOf(
                                                    AimobixColors.FlameOrange.copy(alpha = 0.72f),
                                                    AimobixColors.BorderSubtle.copy(alpha = 0.35f),
                                                )
                                            )
                                        ),
                                )
                            }

                            Spacer(modifier = Modifier.width(10.dp))

                            // Linear strip card
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(
                                        if (isSelected) {
                                            Brush.horizontalGradient(
                                                listOf(
                                                    AimobixColors.FlameOrange.copy(alpha = 0.20f),
                                                    AimobixColors.CardSurface,
                                                )
                                            )
                                        } else {
                                            Brush.horizontalGradient(
                                                listOf(
                                                    AimobixColors.CardSurface,
                                                    AimobixColors.CardSurface,
                                                )
                                            )
                                        }
                                    )
                                    .border(
                                        width = 1.dp,
                                        color = if (isSelected) {
                                            AimobixColors.AmberMid.copy(alpha = 0.65f)
                                        } else {
                                            AimobixColors.BorderSubtle
                                        },
                                        shape = RoundedCornerShape(18.dp),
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
                                                .background(
                                                    AimobixColors.FlameOrange.copy(alpha = 0.18f)
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Flare,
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
                                                .background(AimobixColors.FlameOrange),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Check,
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

                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    MiniChip(
                                        text = method.engineTag,
                                        accent = AimobixColors.AmberMid,
                                    )
                                    if (manifest.upstreamReleaseTag.isNotBlank()) {
                                        MiniChip(
                                            text = manifest.upstreamReleaseTag,
                                            accent = if (coreBundled) AimobixColors.ConnectedGreen else AimobixColors.TextMuted,
                                            mono = true,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Extensible tail slot at the bottom of the ribbon
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier.width(22.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .border(1.dp, AimobixColors.BorderSubtle, CircleShape),
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(16.dp))
                                .border(1.dp, AimobixColors.BorderSubtle.copy(alpha = 0.7f), RoundedCornerShape(16.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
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

@Composable
private fun MiniChip(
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
            .background(accent.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}
