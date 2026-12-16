package io.aimobix.vpn.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.AimobixApp
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.AppSettings
import io.aimobix.vpn.ui.components.GlassToggleSwitch
import io.aimobix.vpn.ui.components.GlobeGlassBadge
import io.aimobix.vpn.ui.components.LanguageGlassBadge
import io.aimobix.vpn.ui.components.RoutingGlassBadge
import io.aimobix.vpn.ui.components.glassSurface
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Liquid-Glass Settings screen with sculpted 3D glass icons, custom glossy toggle switches,
 * and a clean floating header.
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    copy: AimobixCopy,
    onToggleSmartRouting: (Boolean) -> Unit,
    onToggleAutoRefreshIp: (Boolean) -> Unit,
    onChangeLanguage: (AppLanguage) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var lastCrash by remember { mutableStateOf(AimobixApp.readLastCrash(context)) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 18.dp, bottom = 132.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Minimal floating gradient title (matches Home's borderless liquid-glass minimalism)
        Text(
            text = copy.settings,
            style = TextStyle(
                fontSize = 26.sp,
                fontWeight = FontWeight.ExtraBold,
                brush = Brush.linearGradient(
                    colors = listOf(Color.White, Color(0xFFFFEAB0), AimobixColors.AmberMid),
                ),
            ),
            modifier = Modifier.padding(horizontal = 4.dp),
        )

        GlassSettingsCard(title = copy.generalSectionTitle) {
            ToggleRow(
                badge = { RoutingGlassBadge(size = 38.dp) },
                title = copy.smartRouting,
                subtitle = copy.smartRoutingDesc,
                checked = settings.smartRouting,
                onCheckedChange = onToggleSmartRouting,
            )

            Spacer(modifier = Modifier.height(16.dp))

            ToggleRow(
                badge = { GlobeGlassBadge(size = 38.dp) },
                title = copy.autoRefreshIp,
                subtitle = copy.autoRefreshIpDesc,
                checked = settings.autoRefreshIp,
                onCheckedChange = onToggleAutoRefreshIp,
            )

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LanguageGlassBadge(size = 38.dp)
                    Text(
                        text = copy.language,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.TextPrimary,
                    )
                }
                Row(
                    modifier = Modifier
                        .glassSurface(
                            shape = RoundedCornerShape(percent = 50),
                            topAlpha = 0.14f,
                            bottomAlpha = 0.04f,
                            borderTopAlpha = 0.30f,
                            tintAlpha = 0.48f,
                        )
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    LanguageChip(
                        label = "فارسی",
                        selected = settings.language == AppLanguage.FA,
                        onClick = { onChangeLanguage(AppLanguage.FA) },
                    )
                    LanguageChip(
                        label = "EN",
                        selected = settings.language == AppLanguage.EN,
                        onClick = { onChangeLanguage(AppLanguage.EN) },
                    )
                }
            }
        }

        if (lastCrash.isNotBlank()) {
            GlassSettingsCard(title = copy.crashLogTitle) {
                Text(
                    text = lastCrash.take(700),
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    fontFamily = FontFamily.Monospace,
                    color = AimobixColors.ErrorRed.copy(alpha = 0.92f),
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallGlassChip(
                        text = copy.copyLabel,
                        accent = AimobixColors.AmberGold,
                        onClick = { clipboard.setText(AnnotatedString(lastCrash)) },
                    )
                    SmallGlassChip(
                        text = copy.clearLabel,
                        accent = AimobixColors.TextSecondary,
                        onClick = {
                            AimobixApp.clearLastCrash(context)
                            lastCrash = ""
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun GlassSettingsCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .glassSurface(
                shape = RoundedCornerShape(28.dp),
                topAlpha = 0.18f,
                bottomAlpha = 0.06f,
                borderTopAlpha = 0.38f,
                borderBottomAlpha = 0.10f,
                accentTint = AimobixColors.AmberMid,
                borderWidth = 1.05.dp,
                tintColor = Color(0xFF131625),
                tintAlpha = 0.50f,
            )
            .padding(18.dp),
    ) {
        Text(
            text = title,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
            color = AimobixColors.AmberGold,
        )
        Spacer(modifier = Modifier.height(16.dp))
        content()
    }
}

@Composable
private fun SmallGlassChip(
    text: String,
    accent: Color,
    onClick: () -> Unit,
) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        color = accent,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(accent.copy(alpha = 0.16f))
            .border(0.8.dp, accent.copy(alpha = 0.38f), RoundedCornerShape(percent = 50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun ToggleRow(
    badge: @Composable () -> Unit,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).padding(end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            badge()
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = title,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AimobixColors.TextPrimary,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = AimobixColors.TextSecondary,
                )
            }
        }
        GlassToggleSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun LanguageChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bg by animateColorAsState(
        targetValue = if (selected) AimobixColors.AmberMid else Color.Transparent,
        animationSpec = tween(220),
        label = "langBg",
    )
    val fg by animateColorAsState(
        targetValue = if (selected) Color.Black else AimobixColors.TextSecondary,
        animationSpec = tween(220),
        label = "langFg",
    )
    Text(
        text = label,
        fontSize = 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = fg,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 6.dp),
    )
}
