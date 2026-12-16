package io.aimobix.vpn.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.strings.AimobixLinks
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Liquid-glass chooser modal triggered by the 3D YouTube glass icon:
 *  - Option 1: یوتیوب 1 / YouTube 1 (subtitle: Aimobix) -> https://youtube.com/@aimobix
 *  - Option 2: یوتیوب 2 / YouTube 2 (subtitle: Aimobixnet) -> https://youtube.com/@aimobixnet
 */
@Composable
fun YouTubeChooserDialog(
    visible: Boolean,
    copy: AimobixCopy,
    onSelectUrl: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(150)),
        modifier = Modifier.zIndex(20f),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.62f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                )
                .padding(horizontal = 28.dp),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedVisibility(
                visible = visible,
                enter = scaleIn(
                    initialScale = 0.88f,
                    animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
                ) + fadeIn(tween(180)),
                exit = scaleOut(targetScale = 0.92f, animationSpec = tween(140)) + fadeOut(tween(140)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .glassSurface(
                            shape = RoundedCornerShape(30.dp),
                            topAlpha = 0.20f,
                            bottomAlpha = 0.08f,
                            borderTopAlpha = 0.46f,
                            borderBottomAlpha = 0.14f,
                            accentTint = Color(0xFFFF4D61),
                            borderWidth = 1.1.dp,
                            tintColor = Color(0xFF14111A),
                            tintAlpha = 0.84f,
                        )
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    YouTubeGlassBadge(size = 54.dp)

                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = copy.youtubeChooserTitle,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.TextPrimary,
                        textAlign = TextAlign.Center,
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    YouTubeOptionRow(
                        title = copy.youtubeOne,
                        subtitle = "Aimobix",
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelectUrl(AimobixLinks.YOUTUBE_1_URL)
                        },
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    YouTubeOptionRow(
                        title = copy.youtubeTwo,
                        subtitle = "Aimobixnet",
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelectUrl(AimobixLinks.YOUTUBE_2_URL)
                        },
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = copy.cancel,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = AimobixColors.TextSecondary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(percent = 50))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(0.7.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(percent = 50))
                            .clickable(onClick = onDismiss)
                            .padding(vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun YouTubeOptionRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .glassSurface(
                shape = RoundedCornerShape(20.dp),
                topAlpha = 0.14f,
                bottomAlpha = 0.05f,
                borderTopAlpha = 0.34f,
                borderBottomAlpha = 0.10f,
                accentTint = Color(0xFFFF4D61),
                tintColor = Color(0xFF221015),
                tintAlpha = 0.58f,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        YouTubeGlassBadge(size = 38.dp)
        Spacer(modifier = Modifier.width(12.dp))
        Column {
            Text(
                text = title,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.TextPrimary,
            )
            Text(
                text = subtitle,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = AimobixColors.TextSecondary,
            )
        }
    }
}
