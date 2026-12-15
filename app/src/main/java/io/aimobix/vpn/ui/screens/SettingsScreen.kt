package io.aimobix.vpn.ui.screens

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.AimobixApp
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.AppSettings
import io.aimobix.vpn.ui.components.glassSurface
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Minimal frosted-glass Settings screen containing only Connection Settings
 * (smart routing, auto-refresh IP, language selector) plus an optional local
 * crash diagnostics card shown exclusively when a prior crash log exists.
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
            .padding(top = 14.dp, bottom = 128.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Frosted glass header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .glassSurface(
                    shape = RoundedCornerShape(22.dp),
                    topAlpha = 0.11f,
                    bottomAlpha = 0.04f,
                    borderTopAlpha = 0.24f,
                    borderBottomAlpha = 0.07f,
                    accentTint = AimobixColors.AmberMid,
                    tintAlpha = 0.44f,
                )
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = copy.settings,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.TextPrimary,
            )
        }

        // Connection settings card (the single kept settings section)
        GlassSettingsCard(title = copy.generalSectionTitle) {
            ToggleRow(
                title = copy.smartRouting,
                subtitle = copy.smartRoutingDesc,
                checked = settings.smartRouting,
                onCheckedChange = onToggleSmartRouting,
            )
            Spacer(modifier = Modifier.height(14.dp))
            ToggleRow(
                title = copy.autoRefreshIp,
                subtitle = copy.autoRefreshIpDesc,
                checked = settings.autoRefreshIp,
                onCheckedChange = onToggleAutoRefreshIp,
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = copy.language,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = AimobixColors.TextPrimary,
                )
                Row(
                    modifier = Modifier
                        .glassSurface(
                            shape = RoundedCornerShape(percent = 50),
                            topAlpha = 0.10f,
                            bottomAlpha = 0.03f,
                            borderTopAlpha = 0.22f,
                            tintAlpha = 0.50f,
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

        // Shown ONLY if a prior uncaught crash was recorded locally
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
                shape = RoundedCornerShape(26.dp),
                topAlpha = 0.13f,
                bottomAlpha = 0.04f,
                borderTopAlpha = 0.28f,
                borderBottomAlpha = 0.08f,
                accentTint = AimobixColors.AmberMid,
                borderWidth = 1.dp,
                tintColor = Color(0xFF121018),
                tintAlpha = 0.56f,
            )
            .padding(18.dp),
    ) {
        Text(
            text = title,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
            color = AimobixColors.AmberMid,
        )
        Spacer(modifier = Modifier.height(14.dp))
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
            .background(accent.copy(alpha = 0.14f))
            .border(0.8.dp, accent.copy(alpha = 0.36f), RoundedCornerShape(percent = 50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun ToggleRow(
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
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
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
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = AimobixColors.AmberMid,
                uncheckedThumbColor = AimobixColors.TextSecondary,
                uncheckedTrackColor = Color.White.copy(alpha = 0.08f),
                uncheckedBorderColor = Color.White.copy(alpha = 0.22f),
            ),
        )
    }
}

@Composable
private fun LanguageChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        color = if (selected) Color.Black else AimobixColors.TextSecondary,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) AimobixColors.AmberMid else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}
