package io.aimobix.vpn.ui.screens

import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.AimobixApp
import io.aimobix.vpn.BuildConfig
import io.aimobix.vpn.R
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.data.InstalledAppsRepository
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.GlobalDnsResolver
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.AppRoutingMode
import io.aimobix.vpn.model.AppSettings
import io.aimobix.vpn.model.DnsConfig
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.DnsTestResult
import io.aimobix.vpn.model.InstalledAppInfo
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.LogLevel
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.components.GlassToggleSwitch
import io.aimobix.vpn.ui.components.GlobeGlassBadge
import io.aimobix.vpn.ui.components.LanguageGlassBadge
import io.aimobix.vpn.ui.components.RoutingGlassBadge
import io.aimobix.vpn.ui.components.glassSurface
import io.aimobix.vpn.ui.components.ThemePresetPickerGrid
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import io.aimobix.vpn.ui.theme.AimobixThemePalette
import io.aimobix.vpn.ui.theme.AimobixThemePalettes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
 * Clean accordion-style global Aimobix Settings:
 *  - Every section starts COLLAPSED so the screen is calm and uncluttered.
 *  - Tapping a section header expands/collapses it smoothly.
 *  - Changes do NOT disconnect/restart the active VPN — exiting Settings notifies the user.
 *  - Exception: tapping **Update** inside Ads & Spam Filter immediately updates AND applies live!
 *  - Shows clean **`Aimobix · v1.0.0`** (no `draft` text on phone).
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    adBlockLiveNotice: Boolean = false,
    copy: AimobixCopy,
    onToggleAutoRefreshIp: (Boolean) -> Unit,
    onChangeLanguage: (AppLanguage) -> Unit,
    onConfirmThemePreset: (AimobixThemePalette) -> Unit,
    onOpenCustomThemePicker: () -> Unit,
    onChangeAppRoutingMode: (AppRoutingMode) -> Unit,
    onUpdateExcludedPackages: (Set<String>) -> Unit,
    onToggleBlockAds: (Boolean) -> Unit,
    onManualUpdateAdBlock: () -> Unit,
    onUpdateDnsConfig: (DnsConfig) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    val activeEngine = remember(settings.selectedMethodId) { MethodRegistry.engineFor(settings.selectedMethodId) }
    val caps = activeEngine.capabilities
    val effectiveMode = caps.effectiveDns(settings.dnsConfig).mode
    val activeMethodLabel = if (settings.language == AppLanguage.FA) activeEngine.descriptor.nameFa else activeEngine.descriptor.nameEn

    val adStatus by AdBlockRepository.status.collectAsState()
    val vpnState by VpnStateBus.state.collectAsState()
    val logEntries by AppLog.entries.collectAsState()

    var lastCrash by remember { mutableStateOf(AimobixApp.readLastCrash(context)) }
    var stagedThemePalette by remember { mutableStateOf<AimobixThemePalette?>(null) }
    var selectedLogCategory by remember { mutableStateOf<LogCategory?>(null) }
    var errorsOnly by remember { mutableStateOf(false) }
    var lanternLogTail by remember { mutableStateOf("") }
    var copyingLogs by remember { mutableStateOf(false) }
    var exportingLogs by remember { mutableStateOf(false) }
    var copiedLogs by remember { mutableStateOf(false) }

    // Accordion section expansion state — ALL collapsed by default!
    var secTheme by remember { mutableStateOf(false) }
    var secGeneral by remember { mutableStateOf(false) }
    var secSplit by remember { mutableStateOf(false) }
    var secAdBlock by remember { mutableStateOf(false) }
    var secDns by remember { mutableStateOf(false) }
    var secLogs by remember { mutableStateOf(false) }

    var installedApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(false) }
    var appLoadFailed by remember { mutableStateOf(false) }
    var appReloadVersion by remember { mutableStateOf(0) }
    val appLoadEpoch = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    var splitSearch by remember { mutableStateOf("") }

    val dnsTestResults = remember { mutableStateMapOf<String, DnsTestResult>() }
    val dnsTestingKeys = remember { mutableStateMapOf<String, Boolean>() }

    var customDot by remember(settings.dnsConfig.customDot) { mutableStateOf(settings.dnsConfig.customDot) }
    var customDoh by remember(settings.dnsConfig.customDoh) { mutableStateOf(settings.dnsConfig.customDoh) }
    var customV4Primary by remember(settings.dnsConfig.customIpv4Primary) { mutableStateOf(settings.dnsConfig.customIpv4Primary) }
    var customV4Secondary by remember(settings.dnsConfig.customIpv4Secondary) { mutableStateOf(settings.dnsConfig.customIpv4Secondary) }
    var customV6Primary by remember(settings.dnsConfig.customIpv6Primary) { mutableStateOf(settings.dnsConfig.customIpv6Primary) }
    var customV6Secondary by remember(settings.dnsConfig.customIpv6Secondary) { mutableStateOf(settings.dnsConfig.customIpv6Secondary) }
    var customError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(secSplit, appReloadVersion) {
        val loadEpoch = appLoadEpoch.incrementAndGet()
        if (secSplit) {
            loadingApps = true
            appLoadFailed = false
            try {
                // Local PackageManager query runs on Dispatchers.IO; it does not
                // depend on Internet and refreshes when the picker is reopened.
                installedApps = InstalledAppsRepository.loadApps(context, forceReload = true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                appLoadFailed = true
            } finally {
                // Closing the accordion cancels this effect. Without finally the
                // next open can remain permanently stuck in the loading state.
                if (appLoadEpoch.get() == loadEpoch) loadingApps = false
            }
        } else {
            loadingApps = false
        }
    }

    LaunchedEffect(secLogs) {
        if (secLogs) {
            while (true) {
                val (tail, crash) = withContext(Dispatchers.IO) {
                    AppLog.readLanternTail(maxLines = 80) to AimobixApp.readLastCrash(context)
                }
                lanternLogTail = tail
                lastCrash = crash
                delay(750L)
            }
        }
    }

    LaunchedEffect(copiedLogs) {
        if (copiedLogs) {
            delay(2_000L)
            copiedLogs = false
        }
    }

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
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = copy.settings,
                style = TextStyle(
                    fontSize = 26.sp,
                    fontWeight = FontWeight.ExtraBold,
                    brush = Brush.linearGradient(
                        colors = listOf(Color.White, AimobixColors.WordmarkHighlight, AimobixColors.AmberMid),
                    ),
                ),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = activeMethodLabel,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AimobixColors.ConnectedGreen,
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .background(AimobixColors.ConnectedGreen.copy(alpha = 0.14f))
                        .border(0.7.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.36f), RoundedCornerShape(percent = 50))
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                )
                Text(
                    text = "Aimobix ${BuildConfig.VERSION_NAME.substringBefore(" (")}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = AimobixColors.AmberGold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .background(AimobixColors.AmberGold.copy(alpha = 0.14f))
                        .border(0.7.dp, AimobixColors.AmberGold.copy(alpha = 0.36f), RoundedCornerShape(percent = 50))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        // 0. Theme & Launcher Icon (Collapsed by default)
        val activeThemePalette = AimobixThemePalettes.resolve(settings)
        val customThemePreview = AimobixThemePalettes.buildCustom(
            isMono = settings.customThemeMono,
            primaryColor = Color(settings.customThemePrimaryArgb),
            secondaryColor = Color(settings.customThemeSecondaryArgb),
        )
        AccordionSettingsCard(
            title = if (settings.language == AppLanguage.FA) "تم و ظاهر برنامه" else "Theme & Icon",
            summary = if (settings.language == AppLanguage.FA) activeThemePalette.nameFa else activeThemePalette.nameEn,
            expanded = secTheme,
            onToggle = { secTheme = !secTheme },
        ) {
            ThemePresetPickerGrid(
                activeThemeId = settings.themeId,
                customPalette = customThemePreview,
                language = settings.language,
                stagedPalette = stagedThemePalette,
                onStagePreset = { palette -> stagedThemePalette = palette },
                onConfirmStagedPreset = { palette ->
                    stagedThemePalette = null
                    onConfirmThemePreset(palette)
                },
                onOpenCustomPicker = onOpenCustomThemePicker,
            )
        }

        // 1. General Settings (Collapsed by default)
        AccordionSettingsCard(
            title = copy.generalSectionTitle,
            summary = if (settings.language == AppLanguage.FA) "فارسی" else "EN",
            expanded = secGeneral,
            onToggle = { secGeneral = !secGeneral },
        ) {
            ToggleRow(
                badge = { GlobeGlassBadge(size = 36.dp) },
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

        // 2. Global Split Tunnel (Collapsed by default)
        AccordionSettingsCard(
            title = copy.splitTunnelTitle,
            summary = if (settings.appRoutingMode == AppRoutingMode.ALL_APPS) {
                copy.splitAllApps
            } else {
                "${settings.excludedPackages.size} ${copy.splitExcludedCount}"
            },
            expanded = secSplit,
            onToggle = { secSplit = !secSplit },
        ) {
            Text(
                text = copy.splitTunnelDesc,
                fontSize = 10.5.sp,
                color = AimobixColors.TextSecondary,
            )
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(percent = 50))
                    .background(Color.White.copy(alpha = 0.06f))
                    .border(0.8.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(percent = 50))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ModePill(
                    label = copy.splitAllApps,
                    selected = settings.appRoutingMode == AppRoutingMode.ALL_APPS,
                    modifier = Modifier.weight(1f),
                    onClick = { onChangeAppRoutingMode(AppRoutingMode.ALL_APPS) },
                )
                ModePill(
                    label = copy.splitExcludeSelected,
                    selected = settings.appRoutingMode == AppRoutingMode.EXCLUDE_SELECTED,
                    modifier = Modifier.weight(1f),
                    onClick = { onChangeAppRoutingMode(AppRoutingMode.EXCLUDE_SELECTED) },
                )
            }

            if (settings.appRoutingMode == AppRoutingMode.ALL_APPS) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = copy.splitAllAppsNote,
                    fontSize = 11.5.sp,
                    color = AimobixColors.TextSecondary,
                )
            } else {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SmallGlassChip(
                        text = "🇮🇷 ${copy.splitSelectIranian}",
                        accent = AimobixColors.ConnectedGreen,
                        onClick = {
                            val detected = InstalledAppsRepository.detectIranianPackages(installedApps)
                            onUpdateExcludedPackages(settings.excludedPackages + detected)
                        },
                    )
                    SmallGlassChip(
                        text = copy.splitClearApps,
                        accent = AimobixColors.TextSecondary,
                        onClick = { onUpdateExcludedPackages(emptySet()) },
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.44f))
                        .border(0.7.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 11.dp, vertical = 9.dp),
                ) {
                    if (splitSearch.isEmpty()) {
                        Text(
                            text = copy.splitSearchHint,
                            fontSize = 11.5.sp,
                            color = AimobixColors.TextSecondary.copy(alpha = 0.65f),
                        )
                    }
                    BasicTextField(
                        value = splitSearch,
                        onValueChange = { splitSearch = it },
                        singleLine = true,
                        textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 12.sp),
                        cursorBrush = SolidColor(AimobixColors.AmberGold),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                if (loadingApps) {
                    Text(copy.splitLoadingApps, fontSize = 11.sp, color = AimobixColors.TextSecondary)
                } else if (appLoadFailed || installedApps.isEmpty()) {
                    Text(
                        text = if (settings.language == AppLanguage.FA)
                            "فهرست برنامه‌ها در دسترس نیست؛ دوباره تلاش کنید. این فهرست به اینترنت نیاز ندارد."
                        else "The app list is unavailable; retry. It does not require Internet.",
                        fontSize = 11.sp,
                        color = AimobixColors.TextSecondary,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    SmallGlassChip(
                        text = if (settings.language == AppLanguage.FA) "تلاش دوباره" else "Retry",
                        accent = AimobixColors.AmberGold,
                        onClick = { appReloadVersion++ },
                    )
                } else {
                    val filtered = remember(installedApps, splitSearch, settings.excludedPackages) {
                        val q = splitSearch.trim().lowercase()
                        val base = if (q.isEmpty()) installedApps else installedApps.filter {
                            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
                        }
                        base.sortedWith(
                            compareByDescending<InstalledAppInfo> { settings.excludedPackages.contains(it.packageName) }
                                .thenByDescending { it.isIranian }
                                .thenBy { it.label.lowercase() }
                        )
                    }
                    // LazyColumn is only legal with a FINITE max height. This list sits
                    // inside a verticalScroll Column, whose children otherwise measure
                    // with an infinite max — that combination crashed with
                    // IllegalStateException on 2026-12-23. A fixed 280.dp box guarantees
                    // a finite constraint on every Compose version.
                    Box(modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                        items(filtered, key = { it.packageName }) { app ->
                            val isEx = settings.excludedPackages.contains(app.packageName)
                            CompactAppToggleRow(
                                app = app,
                                badge = if (app.isIranian) "IR" else null,
                                selected = isEx,
                                onToggle = {
                                    val next = settings.excludedPackages.toMutableSet()
                                    if (isEx) next.remove(app.packageName) else next.add(app.packageName)
                                    onUpdateExcludedPackages(next)
                                },
                            )
                        }
                        }
                    }
                }
            }
        }

        // 3. Global Block ads & spam filter (locked transparently when active method does not run Aimobix's rule-set!)
        val adBlockSupported = caps.supportsCustomAdBlockList
        AccordionSettingsCard(
            title = copy.adBlockSectionTitle,
            summary = when {
                !adBlockSupported && caps.hasBuiltInAdFilter ->
                    "NetShield · ${settings.protonSettings.netShieldLevel}"
                !adBlockSupported ->
                    if (settings.language == AppLanguage.FA) "پشتیبانی نمی‌شود" else "Unsupported"
                settings.blockAds -> String.format(Locale.US, "%,d", adStatus.totalDomains)
                else -> if (settings.language == AppLanguage.FA) "خاموش" else "Off"
            },
            expanded = secAdBlock,
            onToggle = { secAdBlock = !secAdBlock },
        ) {
            if (!adBlockSupported) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(AimobixColors.AmberGold.copy(alpha = 0.14f))
                        .border(0.8.dp, AimobixColors.AmberGold.copy(alpha = 0.42f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = String.format(
                            Locale.US,
                            if (caps.hasBuiltInAdFilter) copy.adBlockNetShieldHint else copy.adBlockUnsupportedHint,
                            activeMethodLabel,
                        ),
                        fontSize = 10.5.sp,
                        lineHeight = 15.sp,
                        color = AimobixColors.AmberGold,
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            if (adBlockSupported && settings.selectedMethodId == "mozilla") {
                Text(
                    text = if (settings.language == AppLanguage.FA)
                        "موزیلا: نام‌های دامنه و DNS معمولی فیلتر می‌شوند؛ DNS رمزگذاری‌شدهٔ برنامه‌ها و اتصال مستقیم به IP ممکن است فیلتر را دور بزنند."
                    else "Mozilla: filters known domain names and ordinary DNS; apps' encrypted DNS and direct IP connections may bypass it.",
                    fontSize = 10.sp,
                    color = AimobixColors.TextSecondary,
                )
                Spacer(modifier = Modifier.height(10.dp))
            }

            Column(modifier = Modifier.alpha(if (adBlockSupported) 1f else 0.45f)) {
                ToggleRow(
                    badge = { RoutingGlassBadge(size = 36.dp) },
                    title = copy.adBlockToggle,
                    subtitle = copy.adBlockDesc,
                    checked = adBlockSupported && settings.blockAds,
                    enabled = adBlockSupported,
                    onCheckedChange = { if (adBlockSupported) onToggleBlockAds(it) },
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
                            color = if (adBlockSupported && settings.blockAds) AimobixColors.ConnectedGreen else AimobixColors.TextPrimary,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${copy.adBlockLastSyncLabel}: $lastSyncFormatted (${adStatus.activeSources}/${adStatus.totalSources})",
                            fontSize = 10.sp,
                            color = AimobixColors.TextSecondary,
                        )
                        if (adBlockLiveNotice && adBlockSupported) {
                            Text(
                                text = copy.adBlockUpdatedLive,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.ConnectedGreen,
                            )
                        } else if (!adStatus.lastError.isNullOrBlank()) {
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
                        enabled = adBlockSupported && !adStatus.isUpdating,
                        onClick = { if (adBlockSupported && !adStatus.isUpdating) onManualUpdateAdBlock() },
                    )
                }
            }
        }

        // 4. Global DNS & Auto MTU (Collapsed by default)
        AccordionSettingsCard(
            title = copy.dnsSectionTitle,
            summary = effectiveMode.name,
            expanded = secDns,
            onToggle = { secDns = !secDns },
        ) {
            val manualMtu = settings.protonSettings.mtuOverride.takeIf {
                settings.selectedMethodId == "proton" && it > 0
            }
            if (caps.supportsAutoMtu) Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.05f))
                    .border(0.6.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = if (manualMtu != null) "MTU" else copy.mtuAutoLabel, fontSize = 11.5.sp, color = AimobixColors.TextSecondary)
                Text(
                    text = when {
                        manualMtu != null -> "$manualMtu B"
                        vpnState.phase == io.aimobix.vpn.model.ConnectionPhase.CONNECTED &&
                            vpnState.activeMethodId == settings.selectedMethodId && vpnState.lastAutoMtu > 0 ->
                            "${vpnState.lastAutoMtu} B"
                        else -> "Auto"
                    },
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
                    val modeSupported = caps.supportsDns(mode)
                    val selected = effectiveMode == mode
                    FilterChipPill(
                        label = if (modeSupported) mode.name else "🔒 ${mode.name}",
                        selected = selected,
                        accent = AimobixColors.AmberMid,
                        enabled = modeSupported,
                        onClick = {
                            if (!modeSupported || mode == settings.dnsConfig.mode) return@FilterChipPill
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

            if (!caps.supportsCustomIpDns) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (settings.language == AppLanguage.FA)
                        "DNS سفارشی برای ترافیک دستگاه در متود $activeMethodLabel فعلاً پشتیبانی نمی‌شود."
                    else "Custom DNS for device traffic is not currently supported by $activeMethodLabel.",
                    fontSize = 10.sp,
                    color = AimobixColors.TextSecondary,
                )
            } else if (settings.selectedMethodId == "mozilla" &&
                (settings.dnsConfig.mode == DnsMode.IPV4 || settings.dnsConfig.mode == DnsMode.IPV6)
            ) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (settings.language == AppLanguage.FA)
                        "Mozilla درگاه ۵۳ را عبور نمی‌دهد: برای Cloudflare، Google، Quad9، AdGuard و OpenDNS همان سرویس با DoH از داخل تونل پرسیده می‌شود؛ بقیه‌ی آدرس‌ها مستقیم و بیرون از تونل پرسیده می‌شوند (اپراتور آن‌ها را می‌بیند). از اتصال بعدی اعمال می‌شود."
                    else "Mozilla does not carry port 53: Cloudflare, Google, Quad9, AdGuard and OpenDNS are asked over DoH inside the tunnel; other addresses are asked directly, outside the tunnel (your provider can see them). Applies on the next connection.",
                    fontSize = 10.sp,
                    color = AimobixColors.AmberGold,
                    lineHeight = 14.sp,
                )
            }

            if (!caps.supportsEncryptedDns) {
                Spacer(modifier = Modifier.height(8.dp))
                val usingLocked = settings.dnsConfig.mode == DnsMode.DOT || settings.dnsConfig.mode == DnsMode.DOH
                Text(
                    text = if (settings.language == AppLanguage.FA) {
                        if (usingLocked) "🔒 متود $activeMethodLabel از DoT/DoH پشتیبانی نمی‌کند و موقتاً از DNS پیش‌فرض (Auto) استفاده می‌کند."
                        else "🔒 DoT و DoH در متود $activeMethodLabel پشتیبانی نمی‌شوند."
                    } else {
                        if (usingLocked) "🔒 $activeMethodLabel does not support DoT/DoH — using Auto resolver while active."
                        else "🔒 DoT/DoH are unsupported for $activeMethodLabel."
                    },
                    fontSize = 10.sp,
                    color = AimobixColors.AmberGold,
                    lineHeight = 14.sp,
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (effectiveMode == DnsMode.AUTO && !caps.supportsCustomIpDns) return@AccordionSettingsCard
            if (effectiveMode == DnsMode.AUTO) {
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
                        Text(copy.dnsAutoLabel, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = AimobixColors.TextPrimary)
                        Text(copy.dnsAutoDesc, fontSize = 10.sp, color = AimobixColors.TextSecondary)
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
                val activeMode = effectiveMode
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
                                    onUpdateDnsConfig(settings.dnsConfig.copy(mode = activeMode, presetId = preset.id))
                                }
                                .padding(horizontal = 11.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(label, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = AimobixColors.TextPrimary)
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
                                onClick = { runRealDnsTest(preset.id, activeMode, preset.primary, preset.secondary) },
                            )
                        }
                    }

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
                            DnsMode.DOT -> DnsInputField(customDot, copy.dnsCustomDotHint) { customDot = it; customError = null }
                            DnsMode.DOH -> DnsInputField(customDoh, copy.dnsCustomDohHint) { customDoh = it; customError = null }
                            DnsMode.IPV4 -> {
                                DnsInputField(customV4Primary, copy.dnsPrimaryHint) { customV4Primary = it; customError = null }
                                DnsInputField(customV4Secondary, copy.dnsSecondaryOptionalHint) { customV4Secondary = it; customError = null }
                            }
                            DnsMode.IPV6 -> {
                                DnsInputField(customV6Primary, copy.dnsPrimaryHint) { customV6Primary = it; customError = null }
                                DnsInputField(customV6Secondary, copy.dnsSecondaryOptionalHint) { customV6Secondary = it; customError = null }
                            }
                            DnsMode.AUTO -> Unit
                        }
                        if (!customError.isNullOrBlank()) {
                            Text(customError.orEmpty(), fontSize = 10.sp, color = AimobixColors.ErrorRed)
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
                                    } else (p to s) to null
                                }
                                DnsMode.IPV6 -> {
                                    val p = customV6Primary.trim()
                                    val s = customV6Secondary.trim()
                                    if (p.isEmpty() || !DnsConfigHelper.isValidIpv6(p)) {
                                        null to (if (settings.language == AppLanguage.FA) "IPv6 اول معتبر نیست" else "Invalid primary IPv6")
                                    } else if (s.isNotEmpty() && !DnsConfigHelper.isValidIpv6(s)) {
                                        null to (if (settings.language == AppLanguage.FA) "IPv6 دوم معتبر نیست" else "Invalid secondary IPv6")
                                    } else (p to s) to null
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
                                    } else customError = err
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
                                    } else customError = err
                                },
                            )
                        }
                    }
                }
            }
        }

        // 5. Full Live Log viewer (collapsed by default; app logs stream and Lantern tail refreshes every second)
        AccordionSettingsCard(
            title = copy.logSectionTitle,
            summary = "${logEntries.size}",
            expanded = secLogs,
            onToggle = { secLogs = !secLogs },
        ) {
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
                    .takeLast(160)
                    .joinToString("\n") { AppLog.formatEntry(it) }
            }

            val combinedLog = buildString {
                if (filteredText.isNotBlank()) append(filteredText)
                if (lanternLogTail.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n=== ${copy.logLanternLogsLabel} ===\n")
                    append(lanternLogTail)
                }
                if (lastCrash.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n=== ${copy.crashLogTitle} ===\n")
                    append(lastCrash.take(700))
                }
            }
            val logScrollState = rememberScrollState()
            LaunchedEffect(combinedLog) {
                val wasFollowingTail = logScrollState.maxValue - logScrollState.value <= 24
                delay(60L)
                if (wasFollowingTail) logScrollState.animateScrollTo(logScrollState.maxValue)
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
                        .verticalScroll(logScrollState)
                        .padding(10.dp),
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                SmallGlassChip(
                    text = if (exportingLogs) "…" else copy.exportTxtLabel,
                    accent = AimobixColors.ConnectedGreen,
                    onClick = {
                        if (exportingLogs) return@SmallGlassChip
                        exportingLogs = true
                        scope.launch {
                            runCatching {
                                val file = withContext(Dispatchers.IO) {
                                    AppLog.exportToFile(
                                        filesDir = context.filesDir,
                                        filter = selectedLogCategory,
                                        errorsOnly = errorsOnly,
                                        includeLanternLogs = true,
                                    )
                                }
                                val uri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    file,
                                )
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    putExtra(Intent.EXTRA_SUBJECT, file.name)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(sendIntent, file.name))
                            }.onFailure { t ->
                                android.widget.Toast.makeText(
                                    context,
                                    t.message ?: "Could not export log",
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            }
                            exportingLogs = false
                        }
                    },
                )
                SmallGlassChip(
                    text = when {
                        copyingLogs -> "…"
                        copiedLogs -> copy.copiedLabel
                        else -> copy.copyLabel
                    },
                    accent = AimobixColors.AmberGold,
                    onClick = {
                        if (copyingLogs) return@SmallGlassChip
                        copyingLogs = true
                        scope.launch {
                            val full = withContext(Dispatchers.IO) {
                                buildString {
                                    append(
                                        AppLog.formatAll(
                                            filter = selectedLogCategory,
                                            errorsOnly = errorsOnly,
                                            includeLanternLogs = true,
                                        ),
                                    )
                                    if (lastCrash.isNotBlank()) {
                                        append("\n\n=== ${copy.crashLogTitle} ===\n")
                                        append(lastCrash)
                                    }
                                }
                            }
                            clipboard.setText(AnnotatedString(full))
                            copyingLogs = false
                            copiedLogs = true
                        }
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

        // Show the app name and release version without build metadata.
        Text(
            text = "${copy.appName} ${BuildConfig.VERSION_NAME.substringBefore(" (")}",
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = AimobixColors.TextSecondary.copy(alpha = 0.72f),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
        )
    }
}

@Composable
private fun AccordionSettingsCard(
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    val arrowRot by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(220),
        label = "accordionArrow",
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .glassSurface(
                shape = RoundedCornerShape(24.dp),
                topAlpha = if (expanded) 0.17f else 0.12f,
                bottomAlpha = 0.04f,
                borderTopAlpha = if (expanded) 0.42f else 0.28f,
                borderBottomAlpha = 0.10f,
                accentTint = AimobixColors.AmberMid,
                borderWidth = 0.95.dp,
                tintColor = AimobixThemePalettes.darken(AimobixColors.ActivePalette.mid, 0.14f),
                tintAlpha = 0.74f,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (expanded) AimobixColors.AmberGold else AimobixColors.TextPrimary,
                modifier = Modifier.weight(1f),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (summary.isNotBlank()) {
                    Text(
                        text = summary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.TextSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(Color.White.copy(alpha = 0.08f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                Text(
                    text = "▾",
                    fontSize = 14.sp,
                    color = AimobixColors.AmberGold,
                    modifier = Modifier.graphicsLayer { rotationZ = arrowRot },
                )
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(220)) + fadeIn(tween(180)),
            exit = shrinkVertically(tween(180)) + fadeOut(tween(140)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            ) {
                content()
            }
        }
    }
}

@Composable
private fun CompactAppToggleRow(
    app: InstalledAppInfo,
    badge: String?,
    selected: Boolean,
    onToggle: () -> Unit,
) {
    val context = LocalContext.current
    val iconBitmap by produceState<Bitmap?>(initialValue = null, app.packageName) {
        value = withContext(Dispatchers.IO) {
            InstalledAppsRepository.loadIconBitmap(context, app.packageName, 56)
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) Color(0xFF0A241A).copy(alpha = 0.90f)
                else Color(0xFF141826).copy(alpha = 0.85f)
            )
            .border(
                width = if (selected) 1.dp else 0.7.dp,
                color = if (selected) AimobixColors.ConnectedGreen.copy(alpha = 0.58f)
                else Color.White.copy(alpha = 0.12f),
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(onClick = onToggle)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(Color.White.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = iconBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = app.label,
                    modifier = Modifier.size(24.dp).clip(RoundedCornerShape(6.dp)),
                )
            } else {
                Text(app.label.take(1).uppercase(), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = AimobixColors.AmberGold)
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = app.label,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AimobixColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!badge.isNullOrBlank()) {
                    Text(
                        text = badge,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.ConnectedGreen,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(AimobixColors.ConnectedGreen.copy(alpha = 0.18f))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            Text(
                text = app.packageName,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                color = AimobixColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(if (selected) AimobixColors.ConnectedGreen else Color.White.copy(alpha = 0.08f))
                .border(
                    width = 1.dp,
                    color = if (selected) AimobixColors.ConnectedGreen else Color.White.copy(alpha = 0.25f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    painter = painterResource(R.drawable.ic_ui_check),
                    contentDescription = null,
                    tint = Color.Black,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    }
}

@Composable
private fun ModePill(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) AimobixColors.AmberMid else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp, horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) Color.Black else AimobixColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = when {
            !enabled -> AimobixColors.TextSecondary.copy(alpha = 0.42f)
            selected -> Color.Black
            else -> AimobixColors.TextSecondary
        },
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(
                when {
                    !enabled -> Color.White.copy(alpha = 0.03f)
                    selected -> accent
                    else -> Color.White.copy(alpha = 0.08f)
                }
            )
            .border(
                width = 0.7.dp,
                color = when {
                    !enabled -> Color.White.copy(alpha = 0.09f)
                    selected -> accent
                    else -> Color.White.copy(alpha = 0.18f)
                },
                shape = RoundedCornerShape(percent = 50),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

@Composable
private fun SmallGlassChip(
    text: String,
    accent: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        color = if (enabled) accent else AimobixColors.TextSecondary.copy(alpha = 0.45f),
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (enabled) accent.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.04f))
            .border(0.8.dp, if (enabled) accent.copy(alpha = 0.38f) else Color.White.copy(alpha = 0.10f), RoundedCornerShape(percent = 50))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun ToggleRow(
    badge: @Composable () -> Unit,
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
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
        GlassToggleSwitch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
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
