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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.model.AppScreen
import io.aimobix.vpn.ui.components.AimobixLogoVector.drawAimobixMark
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Distinct circular/pill floating bottom dock containing:
 *  - Home screen
 *  - Center elevated circular "A" button (reveals/hides the left-to-down Methods Ribbon)
 *  - Settings screen
 */
@Composable
fun CircularBottomDock(
    currentScreen: AppScreen,
    methodsOpen: Boolean,
    copy: AimobixCopy,
    onHomeClick: () -> Unit,
    onCenterAClick: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current

    val centerScale by animateFloatAsState(
        targetValue = if (methodsOpen) 1.09f else 1f,
        animationSpec = spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMedium),
        label = "centerAScale",
    )

    val centerRotation by animateFloatAsState(
        targetValue = if (methodsOpen) 10f else 0f,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessMedium),
        label = "centerARot",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 28.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        // Outer rounded circular pill dock
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(66.dp)
                .clip(RoundedCornerShape(percent = 50))
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            Color(0xE814141D),
                            Color(0xEC1B1512),
                            Color(0xE814141D),
                        )
                    )
                )
                .border(
                    width = 1.dp,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.14f),
                            AimobixColors.FlameOrange.copy(alpha = 0.18f),
                        )
                    ),
                    shape = RoundedCornerShape(percent = 50),
                )
                .padding(horizontal = 18.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DockNavItem(
                icon = Icons.Rounded.Home,
                label = copy.home,
                selected = currentScreen == AppScreen.HOME && !methodsOpen,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onHomeClick()
                },
            )

            // Reserve breathing space under the elevated center A orb
            Spacer(modifier = Modifier.width(68.dp))

            DockNavItem(
                icon = Icons.Rounded.Tune,
                label = copy.settings,
                selected = currentScreen == AppScreen.SETTINGS && !methodsOpen,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSettingsClick()
                },
            )
        }

        // Elevated circular center "A" button opening the linear left-to-down Methods Ribbon
        Box(
            modifier = Modifier
                .offset(y = (-14).dp)
                .size(64.dp)
                .graphicsLayer {
                    scaleX = centerScale
                    scaleY = centerScale
                    rotationZ = centerRotation
                }
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            if (methodsOpen) Color(0xFF2E1404) else Color(0xFF1A120C),
                            Color(0xFF0A0A0F),
                        )
                    )
                )
                .border(
                    width = if (methodsOpen) 2.dp else 1.4.dp,
                    brush = Brush.linearGradient(
                        colors = if (methodsOpen) {
                            listOf(AimobixColors.AmberGold, AimobixColors.EmberRed)
                        } else {
                            listOf(AimobixColors.AmberMid.copy(alpha = 0.85f), AimobixColors.FlameOrange.copy(alpha = 0.4f))
                        }
                    ),
                    shape = CircleShape,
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
            Canvas(modifier = Modifier.size(34.dp)) {
                drawAimobixMark(
                    fillAlpha = 1f,
                    glowIntensity = if (methodsOpen) 0.95f else 0.55f,
                    drawRim = true,
                )
            }
        }
    }
}

@Composable
private fun DockNavItem(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val tint by animateColorAsState(
        targetValue = if (selected) AimobixColors.AmberGold else AimobixColors.TextMuted,
        animationSpec = tween(260),
        label = "dockTint",
    )
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.06f else 1f,
        animationSpec = spring(dampingRatio = 0.58f, stiffness = Spring.StiffnessMedium),
        label = "dockScale",
    )

    Column(
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) AimobixColors.FlameOrange.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 18.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(21.dp),
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = tint,
        )
    }
}
