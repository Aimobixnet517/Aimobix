package io.aimobix.vpn.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.AimobixApp
import io.aimobix.vpn.BuildConfig
import io.aimobix.vpn.R
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.AppSettings
import io.aimobix.vpn.model.EngineManifest
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors

@Composable
fun SettingsScreen(
    settings: AppSettings,
    manifest: EngineManifest,
    isCheckingEngine: Boolean,
    coreBundled: Boolean,
    copy: AimobixCopy,
    onToggleDailySync: (Boolean) -> Unit,
    onToggleSmartRouting: (Boolean) -> Unit,
    onToggleAutoRefreshIp: (Boolean) -> Unit,
    onChangeLanguage: (AppLanguage) -> Unit,
    onCheckEngineNow: () -> Unit,
    onOpenReleases: (String) -> Unit,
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
            .padding(top = 18.dp, bottom = 122.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = copy.settings,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
            color = AimobixColors.TextPrimary,
        )

        // Optional local diagnostic card shown only if a prior uncaught crash was recorded
        if (lastCrash.isNotBlank()) {
            SettingsCard(title = copy.crashLogTitle) {
                Text(
                    text = lastCrash.take(700),
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    fontFamily = FontFamily.Monospace,
                    color = AimobixColors.ErrorRed.copy(alpha = 0.9f),
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallActionChip(
                        text = copy.copyLabel,
                        accent = AimobixColors.AmberGold,
                        onClick = { clipboard.setText(AnnotatedString(lastCrash)) },
                    )
                    SmallActionChip(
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

        // Lantern engine & daily auto-sync card
        SettingsCard(title = copy.engineSectionTitle) {
            ToggleRow(
                title = copy.engineDailySync,
                subtitle = copy.engineDailySyncDesc,
                checked = settings.dailyEngineSync,
                onCheckedChange = onToggleDailySync,
            )

            Spacer(modifier = Modifier.height(10.dp))

            val commitShort = manifest.upstreamCommit.take(10).ifBlank { "—" }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(AimobixColors.Obsidian.copy(alpha = 0.72f))
                    .border(1.dp, AimobixColors.BorderSubtle, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = "${copy.engineUpstream}: ${manifest.upstreamReleaseTag.ifBlank { "main" }}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.TextPrimary,
                    )
                    Text(
                        text = "commit: $commitShort",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = AimobixColors.TextSecondary,
                    )
                    if (manifest.checksumVerified) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painter = painterResource(R.drawable.ic_ui_verified),
                                contentDescription = null,
                                tint = AimobixColors.ConnectedGreen,
                                modifier = Modifier.size(13.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = copy.engineVerified,
                                fontSize = 10.sp,
                                color = AimobixColors.ConnectedGreen,
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .background(AimobixColors.FlameOrange.copy(alpha = 0.18f))
                        .border(1.dp, AimobixColors.AmberMid.copy(alpha = 0.55f), RoundedCornerShape(percent = 50))
                        .clickable(enabled = !isCheckingEngine, onClick = onCheckEngineNow)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isCheckingEngine) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = AimobixColors.AmberGold,
                        )
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painter = painterResource(R.drawable.ic_ui_refresh),
                                contentDescription = null,
                                tint = AimobixColors.AmberGold,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = copy.engineCheckNow,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
                            )
                        }
                    }
                }
            }

            if (manifest.hasNewerCommit) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = copy.engineNewUpdate,
                    fontSize = 11.sp,
                    color = AimobixColors.AmberGold,
                )
            }

            if (!coreBundled) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = copy.coreMissingHint,
                    fontSize = 11.sp,
                    color = AimobixColors.TextSecondary,
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.White.copy(alpha = 0.04f))
                    .clickable { onOpenReleases(manifest.latestReleaseUrl.ifBlank { BuildConfig.RELEASES_URL }) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = copy.engineOpenReleases,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = AimobixColors.TextPrimary,
                )
                Icon(
                    painter = painterResource(R.drawable.ic_ui_open_in_new),
                    contentDescription = null,
                    tint = AimobixColors.AmberMid,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        // General connection preferences
        SettingsCard(title = copy.generalSectionTitle) {
            ToggleRow(
                title = copy.smartRouting,
                subtitle = copy.smartRoutingDesc,
                checked = settings.smartRouting,
                onCheckedChange = onToggleSmartRouting,
            )
            Spacer(modifier = Modifier.height(12.dp))
            ToggleRow(
                title = copy.autoRefreshIp,
                subtitle = copy.autoRefreshIpDesc,
                checked = settings.autoRefreshIp,
                onCheckedChange = onToggleAutoRefreshIp,
            )
            Spacer(modifier = Modifier.height(14.dp))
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
                        .clip(RoundedCornerShape(percent = 50))
                        .background(AimobixColors.Obsidian)
                        .border(1.dp, AimobixColors.BorderSubtle, RoundedCornerShape(percent = 50))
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

        // Google Play Protect hardening summary
        SettingsCard(title = copy.securitySectionTitle) {
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(AimobixColors.ConnectedGreen.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ui_shield),
                        contentDescription = null,
                        tint = AimobixColors.ConnectedGreen,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = copy.securitySummary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = AimobixColors.TextSecondary,
                )
            }
        }

        // Version & credits
        SettingsCard(title = copy.aboutSectionTitle) {
            Text(
                text = "${copy.appName} — ${copy.versionLabel}",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = AimobixColors.AmberGold,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = copy.creditsLine,
                fontSize = 11.sp,
                lineHeight = 17.sp,
                color = AimobixColors.TextMuted,
            )
        }
    }
}

@Composable
private fun SmallActionChip(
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
            .border(1.dp, accent.copy(alpha = 0.4f), RoundedCornerShape(percent = 50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(AimobixColors.CardSurface)
            .border(1.dp, AimobixColors.BorderSubtle, RoundedCornerShape(24.dp))
            .padding(16.dp),
    ) {
        Text(
            text = title,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
            color = AimobixColors.AmberMid,
        )
        Spacer(modifier = Modifier.height(12.dp))
        content()
    }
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
                uncheckedTrackColor = AimobixColors.Obsidian,
                uncheckedBorderColor = AimobixColors.BorderSubtle,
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
