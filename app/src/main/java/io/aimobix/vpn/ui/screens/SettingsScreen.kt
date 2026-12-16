package io.aimobix.vpn.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.AimobixApp
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.engine.DnsConfigHelper
import io.aimobix.vpn.engine.GlobalDnsResolver
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.AppSettings
import io.aimobix.vpn.model.DnsConfig
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.DnsTestResult
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.LogLevel
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.components.GlassToggleSwitch
import io.aimobix.vpn.ui.components.GlobeGlassBadge
import io.aimobix.vpn.ui.components.LanguageGlassBadge
import io.aimobix.vpn.ui.components.RoutingGlassBadge
import io.aimobix.vpn.ui.components.glassSurface
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun customIdFor(mode: DnsMode): String = when (mode) {
    DnsMode.DOT -> DnsConfigHelper.CUSTOM_ID_DOT
    DnsMode.DOH -> DnsConfigHelper.CUSTOM_ID_DOH
    DnsMode.IPV4 -> DnsConfigHelper.CUSTOM_ID_IPV4
    DnsMode.IPV6 -> DnsConfigHelper.CUSTOM_ID_IPV6
    DnsMode.AUTO -> DnsConfigHelper.AUTO_ID
}

/**
 * Complete global Aimobix Settings screen:
 *  - General (Auto-refresh IP, Language)
 *  - Global Block ads (5 daily sources, 15-min Worker, manual Update button + unique domain count underneath)
 *  - Global DNS & Auto MTU (Auto / DoT / DoH / IPv4 / IPv6, presets with REAL per-DNS Test buttons,
 *    Custom: 1 field for DoT/DoH, 2 fields Primary + Secondary optional for IPv4/IPv6 accepting 1 DNS!)
 *  - Full Live Log viewer (category filters, errors-only toggle, `.lantern/logs` refresh, Copy, Clear)
 *  - Local crash log (if present)
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    copy: AimobixCopy,
    onToggleAutoRefreshIp: (Boolean) -> Unit,
    onChangeLanguage: (AppLanguage) -> Unit,
    onToggleBlockAds: (Boolean) -> Unit,
    onManualUpdateAdBlock: () -> Unit,
    onUpdateDnsConfig: (DnsConfig) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    val adStatus by AdBlockRepository.status.collectAsState()
    val vpnState by VpnStateBus.state.collectAsState()
    val logEntries by AppLog.entries.collectAsState()

    var lastCrash by remember { mutableStateOf(AimobixApp.readLastCrash(context)) }
    var selectedLogCategory by remember { mutableStateOf<LogCategory?>(null) }
    var errorsOnly by remember { mutableStateOf(false) }
    var lanternLogTail by remember { mutableStateOf("") }
    var copiedLogs by remember { mutableStateOf(false) }

    val dnsTestResults = remember { mutableStateMapOf<String, DnsTestResult>() }
    val dnsTestingKeys = remember { mutableStateMapOf<String, Boolean>() }

    var customDot by remember(settings.dnsConfig.customDot) { mutableStateOf(settings.dnsConfig.customDot) }
    var customDoh by remember(settings.dnsConfig.customDoh) { mutableStateOf(settings.dnsConfig.customDoh) }
    var customV4Primary by remember(settings.dnsConfig.customIpv4Primary) { mutableStateOf(settings.dnsConfig.customIpv4Primary) }
    var customV4Secondary by remember(settings.dnsConfig.customIpv4Secondary) { mutableStateOf(settings.dnsConfig.customIpv4Secondary) }
    var customV6Primary by remember(settings.dnsConfig.customIpv6Primary) { mutableStateOf(settings.dnsConfig.customIpv6Primary) }
    var customV6Secondary by remember(settings.dnsConfig.customIpv6Secondary) { mutableStateOf(settings.dnsConfig.customIpv6Secondary) }
    var customError by remember { mutableStateOf<String?>(null) }

    fun runRealDnsTest(targetId: String, mode: DnsMode, primary: String, secondary: String = "") {
        dnsTestingKeys[targetId] = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                GlobalDnsResolver.testDns(
                    targetId = targetId,
                    mode = mode,
                    primary = primary,
                    secondary = secondary,
                )
            }
            dnsTestResults[targetId] = result
            dnsTestingKeys[targetId] = false
        }
    }

    val lastSyncFormatted = remember(adStatus.lastUpdatedEpochMs) {
        if (adStatus.lastUpdatedEpochMs <= 0L) copy.adBlockNeverSynced
        else SimpleDateFormat("HH:mm • yyyy-MM-dd", Locale.US).format(Date(adStatus.lastUpdatedEpochMs))
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp)
            .padding(top = 18.dp, bottom = 136.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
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

        // 1. General Settings
        GlassSettingsCard(title = copy.generalSectionTitle) {
            ToggleRow(
                badge = { GlobeGlassBadge(size = 36.dp) },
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LanguageGlassBadge(size = 36.dp)
                    Text(
                        text = copy.language,
                        fontSize = 14.sp,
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
                            tintAlpha = 0.58f,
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

        // 2. Global Block ads card (multi-source daily + 15-min auto-update + manual Update + domain count)
        GlassSettingsCard(title = copy.adBlockSectionTitle) {
            ToggleRow(
                badge = { RoutingGlassBadge(size = 36.dp) },
                title = copy.adBlockToggle,
                subtitle = copy.adBlockDesc,
                checked = settings.blockAds,
                onCheckedChange = onToggleBlockAds,
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.34f))
                    .border(0.7.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "${String.format(Locale.US, "%,d", adStatus.totalDomains)} ${copy.adBlockDomainsLabel}",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = if (settings.blockAds) AimobixColors.ConnectedGreen else AimobixColors.TextPrimary,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${copy.adBlockLastSyncLabel}: $lastSyncFormatted (${adStatus.activeSources}/${adStatus.totalSources})",
                        fontSize = 10.sp,
                        color = AimobixColors.TextSecondary,
                    )
                    if (!adStatus.lastError.isNullOrBlank()) {
                        Text(
                            text = adStatus.lastError.orEmpty(),
                            fontSize = 9.5.sp,
                            color = AimobixColors.AmberGold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                SmallGlassChip(
                    text = if (adStatus.isUpdating) copy.updatingLabel else copy.updateLabel,
                    accent = AimobixColors.AmberGold,
                    onClick = { if (!adStatus.isUpdating) onManualUpdateAdBlock() },
                )
            }
        }

        // 3. Global DNS & Auto MTU card
        GlassSettingsCard(title = copy.dnsSectionTitle) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.05f))
                    .border(0.6.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = copy.mtuAutoLabel,
                    fontSize = 11.5.sp,
                    color = AimobixColors.TextSecondary,
                )
                Text(
                    text = if (vpnState.lastAutoMtu > 0) "${vpnState.lastAutoMtu} B" else "Auto",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = AimobixColors.ConnectedGreen,
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DnsMode.entries.forEach { mode ->
                    val selected = settings.dnsConfig.mode == mode
                    FilterChipPill(
                        label = mode.name,
                        selected = selected,
                        accent = AimobixColors.AmberMid,
                        onClick = {
                            customError = null
                            val nextPreset = if (mode == DnsMode.AUTO) {
                                DnsConfigHelper.AUTO_ID
                            } else {
                                DnsConfigHelper.presetsFor(mode).firstOrNull()?.id ?: customIdFor(mode)
                            }
                            onUpdateDnsConfig(settings.dnsConfig.copy(mode = mode, presetId = nextPreset))
                        },
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (settings.dnsConfig.mode == DnsMode.AUTO) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF0A241A).copy(alpha = 0.72f))
                        .border(0.8.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = copy.dnsAutoLabel,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextPrimary,
                        )
                        Text(
                            text = copy.dnsAutoDesc,
                            fontSize = 10.sp,
                            color = AimobixColors.TextSecondary,
                        )
                    }
                    DnsTestBadgeButton(
                        testing = dnsTestingKeys["auto"] == true,
                        result = dnsTestResults["auto"],
                        testLabel = copy.testLabel,
                        testingLabel = copy.testingLabel,
                        onClick = { runRealDnsTest("auto", DnsMode.AUTO, "") },
                    )
                }
            } else {
                val activeMode = settings.dnsConfig.mode
                val presets = remember(activeMode) { DnsConfigHelper.presetsFor(activeMode) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    presets.forEach { preset ->
                        val isSelected = settings.dnsConfig.presetId == preset.id
                        val label = if (settings.language == AppLanguage.FA) preset.labelFa else preset.labelEn
                        val epText = listOf(preset.primary, preset.secondary).filter { it.isNotBlank() }.joinToString(" , ")
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (isSelected) Color(0xFF0A241A).copy(alpha = 0.78f)
                                    else Color.Black.copy(alpha = 0.30f)
                                )
                                .border(
                                    width = if (isSelected) 1.dp else 0.7.dp,
                                    color = if (isSelected) AimobixColors.ConnectedGreen.copy(alpha = 0.55f)
                                    else Color.White.copy(alpha = 0.14f),
                                    shape = RoundedCornerShape(14.dp),
                                )
                                .clickable {
                                    customError = null
                                    onUpdateDnsConfig(
                                        settings.dnsConfig.copy(
                                            mode = activeMode,
                                            presetId = preset.id,
                                        )
                                    )
                                }
                                .padding(horizontal = 11.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    text = label,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AimobixColors.TextPrimary,
                                )
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Text(
                                        text = epText,
                                        fontSize = 9.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = AimobixColors.TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            DnsTestBadgeButton(
                                testing = dnsTestingKeys[preset.id] == true,
                                result = dnsTestResults[preset.id],
                                testLabel = copy.testLabel,
                                testingLabel = copy.testingLabel,
                                onClick = {
                                    runRealDnsTest(preset.id, activeMode, preset.primary, preset.secondary)
                                },
                            )
                        }
                    }

                    // Custom DNS editor (1 field for DoT/DoH; Primary + Secondary optional for IPv4/IPv6!)
                    val activeCustomId = customIdFor(activeMode)
                    val isCustomSelected = settings.dnsConfig.presetId == activeCustomId
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                if (isCustomSelected) Color(0xFF1A1524).copy(alpha = 0.85f)
                                else Color.Black.copy(alpha = 0.28f)
                            )
                            .border(
                                width = if (isCustomSelected) 1.dp else 0.7.dp,
                                color = if (isCustomSelected) AimobixColors.AmberGold.copy(alpha = 0.55f)
                                else Color.White.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(16.dp),
                            )
                            .padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${copy.dnsCustomLabel} (${activeMode.name})",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.AmberGold,
                        )

                        when (activeMode) {
                            DnsMode.DOT -> DnsInputField(
                                value = customDot,
                                placeholder = copy.dnsCustomDotHint,
                                onValueChange = { customDot = it; customError = null },
                            )
                            DnsMode.DOH -> DnsInputField(
                                value = customDoh,
                                placeholder = copy.dnsCustomDohHint,
                                onValueChange = { customDoh = it; customError = null },
                            )
                            DnsMode.IPV4 -> {
                                DnsInputField(
                                    value = customV4Primary,
                                    placeholder = copy.dnsPrimaryHint,
                                    onValueChange = { customV4Primary = it; customError = null },
                                )
                                DnsInputField(
                                    value = customV4Secondary,
                                    placeholder = copy.dnsSecondaryOptionalHint,
                                    onValueChange = { customV4Secondary = it; customError = null },
                                )
                            }
                            DnsMode.IPV6 -> {
                                DnsInputField(
                                    value = customV6Primary,
                                    placeholder = copy.dnsPrimaryHint,
                                    onValueChange = { customV6Primary = it; customError = null },
                                )
                                DnsInputField(
                                    value = customV6Secondary,
                                    placeholder = copy.dnsSecondaryOptionalHint,
                                    onValueChange = { customV6Secondary = it; customError = null },
                                )
                            }
                            DnsMode.AUTO -> Unit
                        }

                        if (!customError.isNullOrBlank()) {
                            Text(
                                text = customError.orEmpty(),
                                fontSize = 10.sp,
                                color = AimobixColors.ErrorRed,
                            )
                        }

                        val candidatePair: () -> Pair<Pair<String, String>?, String?> = {
                            when (activeMode) {
                                DnsMode.DOT -> {
                                    val clean = DnsConfigHelper.normalizeDotHost(customDot)
                                    if (DnsConfigHelper.isValidDotHost(clean)) (clean to "") to null
                                    else null to (if (settings.language == AppLanguage.FA) "هاست DoT معتبر نیست" else "Invalid DoT hostname")
                                }
                                DnsMode.DOH -> {
                                    val clean = DnsConfigHelper.normalizeDohUrl(customDoh)
                                    if (DnsConfigHelper.isValidDohUrl(clean)) (clean to "") to null
                                    else null to (if (settings.language == AppLanguage.FA) "آدرس HTTPS DoH معتبر نیست" else "Invalid HTTPS DoH URL")
                                }
                                DnsMode.IPV4 -> {
                                    val p = customV4Primary.trim()
                                    val s = customV4Secondary.trim()
                                    if (p.isEmpty() || !DnsConfigHelper.isValidIpv4(p)) {
                                        null to (if (settings.language == AppLanguage.FA) "IPv4 اول معتبر نیست" else "Invalid primary IPv4")
                                    } else if (s.isNotEmpty() && !DnsConfigHelper.isValidIpv4(s)) {
                                        null to (if (settings.language == AppLanguage.FA) "IPv4 دوم معتبر نیست" else "Invalid secondary IPv4")
                                    } else {
                                        (p to s) to null
                                    }
                                }
                                DnsMode.IPV6 -> {
                                    val p = customV6Primary.trim()
                                    val s = customV6Secondary.trim()
                                    if (p.isEmpty() || !DnsConfigHelper.isValidIpv6(p)) {
                                        null to (if (settings.language == AppLanguage.FA) "IPv6 اول معتبر نیست" else "Invalid primary IPv6")
                                    } else if (s.isNotEmpty() && !DnsConfigHelper.isValidIpv6(s)) {
                                        null to (if (settings.language == AppLanguage.FA) "IPv6 دوم معتبر نیست" else "Invalid secondary IPv6")
                                    } else {
                                        (p to s) to null
                                    }
                                }
                                DnsMode.AUTO -> ("" to "") to null
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DnsTestBadgeButton(
                                testing = dnsTestingKeys[activeCustomId] == true,
                                result = dnsTestResults[activeCustomId],
                                testLabel = copy.testLabel,
                                testingLabel = copy.testingLabel,
                                onClick = {
                                    val (pair, err) = candidatePair()
                                    if (pair != null) {
                                        customError = null
                                        runRealDnsTest(activeCustomId, activeMode, pair.first, pair.second)
                                    } else {
                                        customError = err
                                    }
                                },
                            )
                            SmallGlassChip(
                                text = copy.applyLabel,
                                accent = AimobixColors.ConnectedGreen,
                                onClick = {
                                    val (pair, err) = candidatePair()
                                    if (pair != null) {
                                        customError = null
                                        onUpdateDnsConfig(
                                            settings.dnsConfig.copy(
                                                mode = activeMode,
                                                presetId = activeCustomId,
                                                customDot = customDot.trim(),
                                                customDoh = customDoh.trim(),
                                                customIpv4Primary = customV4Primary.trim(),
                                                customIpv4Secondary = customV4Secondary.trim(),
                                                customIpv6Primary = customV6Primary.trim(),
                                                customIpv6Secondary = customV6Secondary.trim(),
                                            )
                                        )
                                    } else {
                                        customError = err
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        // 4. Full Live Log viewer
        GlassSettingsCard(title = copy.logSectionTitle) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChipPill(
                    label = copy.logAllChip,
                    selected = selectedLogCategory == null,
                    accent = AimobixColors.AmberMid,
                    onClick = { selectedLogCategory = null },
                )
                FilterChipPill(
                    label = copy.logErrorsOnly,
                    selected = errorsOnly,
                    accent = AimobixColors.ErrorRed,
                    onClick = { errorsOnly = !errorsOnly },
                )
                LogCategory.entries.forEach { cat ->
                    FilterChipPill(
                        label = cat.tag,
                        selected = selectedLogCategory == cat,
                        accent = Color(0xFF60A5FA),
                        onClick = { selectedLogCategory = if (selectedLogCategory == cat) null else cat },
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            val filteredText = remember(logEntries, selectedLogCategory, errorsOnly) {
                logEntries
                    .filter { entry ->
                        val catOk = selectedLogCategory == null || entry.category == selectedLogCategory
                        val errOk = !errorsOnly || entry.level == LogLevel.ERROR || entry.level == LogLevel.WARN
                        catOk && errOk
                    }
                    .takeLast(180)
                    .joinToString("\n") { AppLog.formatEntry(it) }
            }

            val combinedLog = buildString {
                if (filteredText.isNotBlank()) append(filteredText)
                if (lanternLogTail.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n=== ${copy.logLanternLogsLabel} ===\n")
                    append(lanternLogTail)
                }
            }

            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text(
                    text = combinedLog.ifBlank { copy.logEmpty },
                    fontSize = 9.5.sp,
                    lineHeight = 13.5.sp,
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.Start,
                    color = if (combinedLog.isBlank()) AimobixColors.TextSecondary else Color(0xFFDCE2F0),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 90.dp, max = 230.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.56f))
                        .border(0.7.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(12.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(10.dp),
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                SmallGlassChip(
                    text = copy.refreshLabel,
                    accent = Color(0xFF60A5FA),
                    onClick = {
                        lanternLogTail = AppLog.readLanternTail(maxLines = 90)
                    },
                )
                SmallGlassChip(
                    text = if (copiedLogs) "✓" else copy.copyLabel,
                    accent = AimobixColors.AmberGold,
                    onClick = {
                        val full = AppLog.formatAll(
                            filter = selectedLogCategory,
                            errorsOnly = errorsOnly,
                            includeLanternLogs = true,
                        )
                        clipboard.setText(AnnotatedString(full))
                        copiedLogs = true
                    },
                )
                SmallGlassChip(
                    text = copy.clearLabel,
                    accent = AimobixColors.TextSecondary,
                    onClick = {
                        AppLog.clear()
                        lanternLogTail = ""
                        copiedLogs = false
                    },
                )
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
private fun DnsInputField(
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color.Black.copy(alpha = 0.50f))
                .border(0.7.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(12.dp))
                .padding(horizontal = 11.dp, vertical = 9.dp),
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = AimobixColors.TextSecondary.copy(alpha = 0.65f),
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(
                    color = AimobixColors.TextPrimary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                ),
                cursorBrush = SolidColor(AimobixColors.AmberGold),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun DnsTestBadgeButton(
    testing: Boolean,
    result: DnsTestResult?,
    testLabel: String,
    testingLabel: String,
    onClick: () -> Unit,
) {
    val label = when {
        testing -> testingLabel
        result == null -> testLabel
        result.ok -> "${result.latencyMs}ms"
        else -> "✕"
    }
    val color = when {
        testing -> AimobixColors.AmberGold
        result == null -> Color(0xFF93C5FD)
        result.ok -> AimobixColors.ConnectedGreen
        else -> AimobixColors.ErrorRed
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(color.copy(alpha = 0.16f))
            .border(0.8.dp, color.copy(alpha = 0.42f), RoundedCornerShape(percent = 50))
            .clickable(enabled = !testing, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        if (result != null && !testing) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(color),
            )
        }
        Text(
            text = label,
            fontSize = 10.5.sp,
            fontFamily = if (result?.ok == true) FontFamily.Monospace else FontFamily.Default,
            fontWeight = FontWeight.SemiBold,
            color = color,
        )
    }
}

@Composable
private fun FilterChipPill(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = if (selected) Color.Black else AimobixColors.TextSecondary,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) accent else Color.White.copy(alpha = 0.08f))
            .border(
                width = 0.7.dp,
                color = if (selected) accent else Color.White.copy(alpha = 0.18f),
                shape = RoundedCornerShape(percent = 50),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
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
                topAlpha = 0.16f,
                bottomAlpha = 0.05f,
                borderTopAlpha = 0.36f,
                borderBottomAlpha = 0.10f,
                accentTint = AimobixColors.AmberMid,
                borderWidth = 1.dp,
                tintColor = Color(0xFF121524),
                tintAlpha = 0.72f,
            )
            .padding(16.dp),
    ) {
        Text(
            text = title,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.3.sp,
            color = AimobixColors.AmberGold,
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
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AimobixColors.TextPrimary,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    fontSize = 10.5.sp,
                    lineHeight = 14.5.sp,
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
