package io.aimobix.vpn.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.slipnet.SlipnetEngine
import io.aimobix.vpn.engine.slipnet.SlipnetProfile
import io.aimobix.vpn.engine.slipnet.SlipnetSources
import io.aimobix.vpn.engine.slipnet.SlipnetStore
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.ui.theme.AimobixColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * SlipNet method settings: the profile list (driven by the cached sources),
 * the source sync controls, and every connection override the CLI exposes —
 * mirroring both the upstream app's settings and the CLI flags.
 */
@Composable
internal fun SlipnetSettingsPanel(
    language: AppLanguage,
    onChanged: () -> Unit,
    onAutoTest: () -> Unit = {},
    autoTesting: Boolean = false,
    /** When non-null, shows the pointer rows to global Settings (split tunneling / routing). */
    onOpenGlobalSettings: (() -> Unit)? = null,
    /** When non-null, shows the «DNS resolver scanner» row (opens the scanner UI). */
    onOpenDnsScanner: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fa = language == AppLanguage.FA

    var settings by remember { mutableStateOf(SlipnetStore.loadSettings(context)) }
    var profiles by remember { mutableStateOf(SlipnetStore.loadProfiles(context)) }
    var syncing by remember { mutableStateOf(false) }
    var syncMessage by remember { mutableStateOf("") }
    var showAdvanced by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var scanMessage by remember { mutableStateOf("") }
    var scanResolvers by remember { mutableStateOf<List<String>>(emptyList()) }

    fun persist(next: SlipnetStore.Settings) {
        settings = next
        SlipnetStore.saveSettings(context, next)
        onChanged()
    }

    fun reload() {
        profiles = SlipnetStore.loadProfiles(context)
        settings = SlipnetStore.loadSettings(context)
    }

    fun refreshSources() {
        if (syncing) return
        syncing = true
        syncMessage = if (fa) "در حال بروزرسانی منابع…" else "Refreshing sources…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { SlipnetSources.syncAll(context) }.getOrNull()
            }
            // Republish so the Configs sheet on the home screen shows the new list.
            runCatching {
                MethodRegistry.engineFor(SlipnetEngineId).refreshServerConfigs(fetchRemote = false)
            }
            reload()
            syncing = false
            syncMessage = when {
                result == null ->
                    if (fa) "بروزرسانی ناموفق بود؛ کانفیگ‌های ذخیره‌شده دست‌نخورده ماندند"
                    else "Refresh failed — your saved configs were kept"
                fa ->
                    "+${result.added} کانفیگ جدید • مجموع ${result.total}" +
                        if (result.failedSources > 0) " • ${result.failedSources} منبع در دسترس نبود" else ""
                else ->
                    "+${result.added} new • ${result.total} total" +
                        if (result.failedSources > 0) " • ${result.failedSources} source(s) unreachable" else ""
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---------- Config sources & offline cache ----------
        SlipnetCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (fa) "منابع کانفیگ" else "Config sources",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = AimobixColors.TextPrimary,
                )
                Text(
                    text = "${profiles.size}",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = AimobixColors.ConnectedGreen,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            val lastSync = settings.lastSyncMs
            Text(
                text = buildString {
                    append(
                        if (fa) "آخرین بروزرسانی: " else "Last updated: ",
                    )
                    append(
                        if (lastSync > 0L) {
                            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(lastSync))
                        } else {
                            if (fa) "هرگز" else "never"
                        },
                    )
                },
                fontSize = 10.5.sp,
                color = AimobixColors.TextSecondary,
            )
            Text(
                text = if (fa) {
                    "کانفیگ‌ها به‌صورت آفلاین ذخیره می‌شوند؛ حتی هنگام قطعی اینترنت قابل اتصال‌اند."
                } else {
                    "Configs are cached on-device — they stay connectable during an internet outage."
                },
                fontSize = 10.sp,
                color = AimobixColors.TextSecondary,
                modifier = Modifier.padding(top = 2.dp, bottom = 6.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { refreshSources() },
                    enabled = !syncing,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF1D4ED8),
                        contentColor = Color.White,
                        disabledContainerColor = Color.White.copy(alpha = 0.10f),
                        disabledContentColor = AimobixColors.TextSecondary,
                    ),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = if (syncing) {
                            if (fa) "…" else "…"
                        } else if (fa) "بروزرسانی روزانه" else "Refresh now",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (syncMessage.isNotBlank()) {
                Text(
                    text = syncMessage,
                    fontSize = 10.5.sp,
                    color = AimobixColors.TextSecondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            SlipnetToggle(
                title = if (fa) "بروزرسانی خودکار روزانه" else "Daily automatic refresh",
                subtitle = if (fa) "هر ۲۴ ساعت، در صورت اتصال اینترنت" else "Every 24 hours while online",
                checked = settings.autoUpdateSources,
            ) { persist(settings.copy(autoUpdateSources = it)) }
        }


        // ---------- System & lifecycle (upstream parity — every row genuinely wired) ----------
        SlipnetCard {
            Text(
                text = if (fa) "اتصال و سیستم" else "Connection & system",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.TextPrimary,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            SlipnetToggle(
                title = if (fa) "اتصال خودکار هنگام روشن‌شدن گوشی" else "Auto-connect on boot",
                subtitle = if (fa) "بعد از ریبوت، اسلیپ‌نت خودش وصل می‌شود" else "SlipNet reconnects automatically after reboot",
                checked = settings.autoConnectOnBoot,
            ) { persist(settings.copy(autoConnectOnBoot = it)) }

            Text(
                text = if (fa) "تایمر خواب (Sleep timer)" else "Sleep timer",
                fontSize = 11.sp,
                color = AimobixColors.TextSecondary,
                modifier = Modifier.padding(top = 6.dp),
            )
            SlipnetChipRow(
                options = listOf(
                    0 to if (fa) "خاموش" else "Off",
                    15 to "۱۵ دقیقه",
                    30 to "۳۰ دقیقه",
                    60 to "۶۰ دقیقه",
                    90 to "۹۰ دقیقه",
                    120 to "۱۲۰ دقیقه",
                ),
                selected = settings.sleepTimerMinutes,
            ) { persist(settings.copy(sleepTimerMinutes = it)) }
            Text(
                text = if (fa) "با اتصال کامل، شمارش معکوس شروع می‌شود و اتصال خودبه‌خود قطع می‌شود."
                    else "Starts counting down on a live connection; disconnects by itself.",
                fontSize = 9.sp,
                color = AimobixColors.TextSecondary,
            )

            SlipnetToggle(
                title = if (fa) "شمارنده مصرف در اعلان" else "Traffic counter in notification",
                subtitle = if (fa) "↓↑ سرعت لحظه‌ای و مجموع مصرف در اعلان اتصال" else "Live ↓↑ rate and totals in the ongoing notification",
                checked = settings.showNotificationTraffic,
            ) { persist(settings.copy(showNotificationTraffic = it)) }

            // Battery optimization exemption — same intent the upstream app opens.
            val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
            val isExempt = runCatching { pm?.isIgnoringBatteryOptimizations(context.packageName) == true }.getOrDefault(false)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.05f))
                    .clickable {
                        val intent = runCatching {
                            if (!isExempt) {
                                android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                    data = android.net.Uri.parse("package:${context.packageName}")
                                }
                            } else {
                                android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            }
                        }.getOrNull()
                        if (intent != null) {
                            runCatching { context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(text = "🔋", fontSize = 15.sp)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (fa) "بهینه‌سازی باتری" else "Battery optimization",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.TextPrimary,
                    )
                    Text(
                        text = if (isExempt) {
                            if (fa) "مستثنی هستید — اتصال در پس‌زمینه پایدار می‌ماند" else "Exempted — the tunnel survives in background"
                        } else {
                            if (fa) "مستثنی نشده‌اید — اندروید ممکن است اتصال را قطع کند؛ ضربه بزنید" else "Not exempted — Android may kill the tunnel; tap to fix"
                        },
                        fontSize = 9.sp,
                        color = if (isExempt) AimobixColors.ConnectedGreen else AimobixColors.AmberGold,
                    )
                }
                Text(text = "›", fontSize = 16.sp, color = AimobixColors.TextSecondary)
            }
        }

        // ---------- Remote DNS quick presets (feeds --dns directly) ----------
        SlipnetCard {
            Text(
                text = if (fa) "سرور DNS ریموت" else "Remote DNS server",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.TextPrimary,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            SlipnetChipRow(
                options = listOf(
                    "" to if (fa) "پیش‌فرض" else "Default",
                    "8.8.8.8" to "Google",
                    "1.1.1.1" to "Cloudflare",
                    "9.9.9.9" to "Quad9",
                    "178.22.122.100" to if (fa) "شکن" else "Shecan",
                    "10.202.10.202" to if (fa) "رادار" else "Radar",
                ),
                selected = settings.dnsOverride,
            ) { persist(settings.copy(dnsOverride = it)) }
            Text(
                text = if (fa) "ایران: شکن (178.22.122.100) یا رادار (10.202.10.202) معمولاً سریع‌تر و بازتر است."
                    else "In Iran, Shecan (178.22.122.100) / Radar (10.202.10.202) are usually fastest.",
                fontSize = 9.sp,
                color = AimobixColors.TextSecondary,
            )
            if (onOpenDnsScanner != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF0E7490).copy(alpha = 0.22f))
                        .border(0.8.dp, Color(0xFF22D3EE).copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                        .clickable { onOpenDnsScanner() }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(text = "📡", fontSize = 15.sp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (fa) "اسکنر DNS — پیدا کردن رزولوورهای سالم" else "DNS Resolver Scanner",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextPrimary,
                        )
                        Text(
                            text = if (fa) "رزولوورهای عمومیِ پاسخ‌گو را برای این تونل اسکن می‌کند" else "Scans public resolvers against this tunnel",
                            fontSize = 9.sp,
                            color = AimobixColors.TextSecondary,
                        )
                    }
                    Text(text = "›", fontSize = 16.sp, color = AimobixColors.TextSecondary)
                }
            }
        }

        // ---------- Routing pointers (implemented at app level — no fake toggles) ----------
        if (onOpenGlobalSettings != null) {
            SlipnetCard {
                Text(
                    text = if (fa) "مسیریابی و ابزارها" else "Routing & tools",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = AimobixColors.TextPrimary,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
                listOf(
                    (if (fa) "Split Tunneling — انتخاب برنامه‌ها" else "Split tunneling — pick apps") to
                        (if (fa) "کدوم برنامه‌ها از تونل رد شوند — تنظیمات کلی اپ" else "Which apps ride the tunnel — app-level Settings"),
                    (if (fa) "Domain Routing / Geo-Bypass" else "Domain routing / Geo-bypass") to
                        (if (fa) "مسیریابی دامنه‌ای و معافیت جغرافیایی — تنظیمات کلی اپ" else "Domain-based routing and geo exemption — app-level Settings"),
                ).forEach { (title, subtitle) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.05f))
                            .clickable { onOpenGlobalSettings() }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(text = "🧭", fontSize = 15.sp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = title,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.TextPrimary,
                            )
                            Text(text = subtitle, fontSize = 9.sp, color = AimobixColors.TextSecondary)
                        }
                        Text(text = "›", fontSize = 16.sp, color = AimobixColors.TextSecondary)
                    }
                }
            }
        }

        // ---------- Profile picker ----------
        SlipnetCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (fa) "کانفیگ‌ها (پروفایل‌ها)" else "Configs (profiles)",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = AimobixColors.TextPrimary,
                )
                Text(
                    text = if (autoTesting) (if (fa) "در حال تست…" else "testing…")
                    else if (fa) "کانفیگ‌ها را تست و بهترین را انتخاب کن" else "auto-pick",
                    fontSize = 9.sp,
                    color = AimobixColors.TextSecondary,
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Button(
                onClick = onAutoTest,
                enabled = !autoTesting,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF0E7490),
                    contentColor = Color.White,
                    disabledContainerColor = Color.White.copy(alpha = 0.10f),
                    disabledContentColor = AimobixColors.TextSecondary,
                ),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    text = if (autoTesting) (if (fa) "⚡ در حال آزمایش کانفیگ‌ها…" else "⚡ testing configs…")
                    else if (fa) "⚡ تست و انتخاب خودکار بهترین کانفیگ" else "⚡ Auto-test & pick the best config",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (profiles.isEmpty()) {
                Text(
                    text = if (fa) {
                        "کانفیگی موجود نیست؛ ابتدا «بروزرسانی روزانه» را بزنید."
                    } else {
                        "No configs yet — tap Refresh first."
                    },
                    fontSize = 11.sp,
                    color = AimobixColors.TextSecondary,
                )
            }
            profiles.forEach { profile ->
                val unsupported = !profile.isSupportedByCli
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            persist(settings.copy(selectedProfileId = profile.id))
                        }
                        .padding(horizontal = 4.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = settings.selectedProfileId == profile.id ||
                            (settings.selectedProfileId.isBlank() &&
                                profile == profiles.firstOrNull { it.isSupportedByCli && !it.isEncrypted }
                                    ?: profiles.firstOrNull { it.isSupportedByCli }),
                        onClick = { persist(settings.copy(selectedProfileId = profile.id)) },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = profile.name.ifBlank {
                                    if (profile.isEncrypted) {
                                        if (fa) "کانفیگ رمزنگاری‌شده" else "Encrypted config"
                                    } else {
                                        profile.tunnelType
                                    }
                                },
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (unsupported) AimobixColors.TextSecondary
                                else AimobixColors.TextPrimary,
                                maxLines = 1,
                            )
                            Text(
                                text = if (profile.isEncrypted) "ENC"
                                else profile.tunnelType.uppercase(Locale.US),
                                fontSize = 8.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF60A5FA),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0xFF60A5FA).copy(alpha = 0.14f))
                                    .padding(horizontal = 5.dp, vertical = 2.dp),
                            )
                            if (unsupported) {
                                Text(
                                    text = if (fa) "غیرپشتیبانی" else "unsupported",
                                    fontSize = 8.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = AimobixColors.AmberGold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(AimobixColors.AmberGold.copy(alpha = 0.16f))
                                        .padding(horizontal = 5.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (profile.domain.isNotBlank()) {
                            Text(
                                text = "${profile.domain}${
                                    if (profile.port > 0) ":${profile.port}" else ""
                                }",
                                fontSize = 9.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = AimobixColors.TextSecondary,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            if (profiles.any { it.isEncrypted }) {
                Text(
                    text = if (fa) {
                        "کانفیگ‌های رمزنگاری‌شده (ENC) فقط با کلید رمز کار می‌کنند — اگر بیلد شما بدون کلید " +
                            "ساخته شده باشد، کلید را در «تنظیمات اتصال → کلید رمز» وارد کنید تا باز شوند."
                    } else {
                        "Encrypted (ENC) configs only work with the key — in a keyless build, type the key " +
                            "under «Connection settings → Config key» to unlock them."
                    },
                    fontSize = 9.5.sp,
                    color = AimobixColors.TextSecondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            if (profiles.any { !it.isSupportedByCli }) {
                Text(
                    text = if (fa) {
                        "انواع ss، slipstream، snowflake و naive توسط CLI این بیلد پشتیبانی نمی‌شوند " +
                            "(متداول‌ترین انواع DNSTT، NoizDNS، VayDNS، SSH، SOCKS5، VLESS و DoH پشتیبانی می‌شوند)."
                    } else {
                        "ss, slipstream, snowflake and naive types are not supported by this build's CLI " +
                            "(the common DNSTT, NoizDNS, VayDNS, SSH, SOCKS5, VLESS and DoH types are)."
                    },
                    fontSize = 9.5.sp,
                    color = AimobixColors.TextSecondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        // ---------- Resolver scanner (CLI `scan --verify`) ----------
        SlipnetCard {
            Text(
                text = if (fa) "اسکنر رزولوور DNS" else "DNS resolver scanner",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.TextPrimary,
            )
            Text(
                text = if (fa) {
                    "سرورهای DNS که با تونل این کانفیگ درست کار می‌کنند را از روی لیست آماده اسکن می‌کند؛ " +
                        "اگر کانفیگ «وصل می‌شود اما ترافیک رد نمی‌کند» این کار اولین راه‌حل است."
                } else {
                    "Probes the bundled resolver pool for the tunnel domain (with pubkey verification). " +
                        "First aid when a config «connects but no traffic passes»."
                },
                fontSize = 9.5.sp,
                color = AimobixColors.TextSecondary,
            )
            Button(
                onClick = {
                    if (!scanning) {
                        scanning = true
                        scanMessage = ""
                        scanResolvers = emptyList()
                        scope.launch {
                            val engine = MethodRegistry.engineFor(SlipnetEngine.ID) as? SlipnetEngine
                            val result = engine?.scanResolvers()
                                ?: SlipnetEngine.ScanResult(false, "SlipNet engine is unavailable", emptyList())
                            scanResolvers = result.resolvers
                            scanMessage = result.message
                            scanning = false
                        }
                    }
                },
                enabled = !scanning,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF334155),
                    contentColor = Color.White,
                    disabledContainerColor = Color.White.copy(alpha = 0.10f),
                    disabledContentColor = AimobixColors.TextSecondary,
                ),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    text = if (scanning) (if (fa) "⏳ در حال اسکن رزولوورها…" else "⏳ scanning resolvers…")
                    else (if (fa) "🔍 اسکن رزولوورهای این کانفیگ" else "🔍 Scan resolvers for this config"),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (scanMessage.isNotBlank()) {
                Text(
                    text = scanMessage,
                    fontSize = 10.sp,
                    color = if (scanResolvers.isNotEmpty()) AimobixColors.ConnectedGreen else AimobixColors.AmberGold,
                )
            }
            if (scanResolvers.isNotEmpty()) {
                Text(
                    text = scanResolvers.take(6).joinToString("  •  "),
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    color = AimobixColors.TextSecondary,
                )
                Button(
                    onClick = { persist(settings.copy(dnsOverride = scanResolvers.first())) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF0E7490),
                        contentColor = Color.White,
                    ),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = if (fa) "⚡ تنظیم «${scanResolvers.first()}» به‌عنوان DNS Override"
                        else "⚡ Set ${scanResolvers.first()} as DNS override",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // ---------- Connection overrides (CLI flags) ----------
        SlipnetCard {
            Text(
                text = if (fa) "تنظیمات اتصال" else "Connection settings",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.TextPrimary,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            SlipnetPasswordField(
                label = if (fa) "کلید رمز کانفیگ‌های ENC (۶۴ هکس، اختیاری)" else "ENC config key (64 hex, optional)",
                value = settings.configKey,
                placeholder = "0123456789abcdef…",
            ) { persist(settings.copy(configKey = it)) }
            Text(
                text = if (fa) {
                    "اگر کلید رسمی SlipNet را دارید اینجا وارد کنید — کانفیگ‌های رمزنگاری‌شده با آن باز می‌شوند. خالی = بدون کلید."
                } else {
                    "Paste the 64-hex SlipNet key here to unlock encrypted configs. Blank = keyless."
                },
                fontSize = 9.5.sp,
                color = AimobixColors.TextSecondary,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            SlipnetToggle(
                title = if (fa) "حالت مستقیم (Direct)" else "Direct mode",
                subtitle = if (fa) "اتصال مستقیم به سرور، بدون مسیریابی DNS" else "Connect straight to the server (authoritative)",
                checked = settings.directMode,
            ) { persist(settings.copy(directMode = it)) }

            SlipnetTextField(
                label = if (fa) "DNS سفارشی (--dns)" else "Custom DNS (--dns)",
                value = settings.dnsOverride,
                placeholder = "1.1.1.1 | 1.1.1.1:853 | https://dns.example/dns-query | tls://…",
            ) { persist(settings.copy(dnsOverride = it.trim())) }
            Text(
                text = if (fa) {
                    "IP ‏، یا IP:پورت، یا DoH (https://…) یا DoT (tls://…). ساده‌ترین راه: «اسکنر رزولوور» پایین و «تنظیم به‌عنوان DNS Override»."
                } else {
                    "IP, IP:port, DoH (https://…) or DoT (tls://…). Easiest: run the resolver scanner below and tap «Set as DNS override»."
                },
                fontSize = 9.sp,
                color = AimobixColors.TextSecondary,
            )

            Text(
                text = if (fa) "اندازهٔ کوئری DNS (--max-query-size)" else "DNS query size (--max-query-size)",
                fontSize = 11.sp,
                color = AimobixColors.TextSecondary,
            )
            SlipnetChipRow(
                options = listOf(
                    0 to if (fa) "پیش‌فرض" else "Default",
                    50 to "50", 60 to "60", 128 to "128", 512 to "512",
                ),
                selected = settings.maxQuerySize,
            ) { persist(settings.copy(maxQuerySize = it)) }
            Text(
                text = if (fa) {
                    "برای DNSTT و NoizDNS مقادیر کوچک (۵۰ تا ۷۰) می‌توانند به اتصال کمک کنند."
                } else {
                    "For DNSTT/NoizDNS, small values (50–70) can help fragile lines."
                },
                fontSize = 9.5.sp,
                color = AimobixColors.TextSecondary,
            )

            Text(
                text = if (fa) "حالت رزولور (--resolver-mode)" else "Resolver mode (--resolver-mode)",
                fontSize = 11.sp,
                color = AimobixColors.TextSecondary,
                modifier = Modifier.padding(top = 6.dp),
            )
            SlipnetChipRow(
                options = listOf(
                    "" to if (fa) "پیش‌فرض" else "Default",
                    "fast" to if (fa) "سریع" else "Fast",
                    "reliable" to if (fa) "پایدار" else "Reliable",
                ),
                selected = settings.resolverMode,
            ) { persist(settings.copy(resolverMode = it)) }

            Text(
                text = if (fa) "تعداد رزولور همزمان (--spread-count)" else "Parallel resolvers (--spread-count)",
                fontSize = 11.sp,
                color = AimobixColors.TextSecondary,
                modifier = Modifier.padding(top = 6.dp),
            )
            SlipnetChipRow(
                options = listOf(
                    0 to if (fa) "پیش‌فرض" else "Default",
                    1 to "1", 2 to "2", 3 to "3", 4 to "4", 5 to "5",
                ),
                selected = settings.spreadCount,
            ) { persist(settings.copy(spreadCount = it)) }

            SlipnetTextField(
                label = if (fa) "اثر انگشت uTLS (--utls)" else "uTLS fingerprint (--utls)",
                value = settings.utls,
                placeholder = "chrome",
            ) { persist(settings.copy(utls = it.trim())) }

            Text(
                text = if (fa) "MTU تونل" else "Tunnel MTU",
                fontSize = 11.sp,
                color = AimobixColors.TextSecondary,
                modifier = Modifier.padding(top = 6.dp),
            )
            SlipnetChipRow(
                options = listOf(
                    512 to "512", 1280 to "1280", 1500 to "1500", 8500 to "8500",
                ),
                selected = settings.mtu,
            ) { persist(settings.copy(mtu = it)) }
            Text(
                text = if (fa) {
                    "پیش‌فرض ۵۱۲ طبق راهنمای رسمی SlipNet؛ در صورت مشکل مقادیر دیگر را امتحان کنید."
                } else {
                    "Defaults to 512 per SlipNet's official guidance; try the others if a profile misbehaves."
                },
                fontSize = 9.5.sp,
                color = AimobixColors.TextSecondary,
            )

            SlipnetTextField(
                label = if (fa) "پورت SOCKS محلی (CLI --port؛ ۰ = خودکار)" else "Local SOCKS port (CLI --port; 0 = auto)",
                value = settings.localPort.takeIf { it > 0 }?.toString().orEmpty(),
                placeholder = if (fa) "خودکار" else "auto",
            ) { persist(settings.copy(localPort = it.trim().toIntOrNull()?.coerceIn(0, 65535) ?: 0)) }

            // ---------- Advanced: VayDNS / DNSTT low-level overrides ----------
            Text(
                text = if (fa) {
                    if (showAdvanced) "▲ تنظیمات پیشرفته (VayDNS / DNSTT)" else "▼ تنظیمات پیشرفته (VayDNS / DNSTT)"
                } else {
                    if (showAdvanced) "▲ Advanced (VayDNS / DNSTT)" else "▼ Advanced (VayDNS / DNSTT)"
                },
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = AimobixColors.AmberGold,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .clickable { showAdvanced = !showAdvanced }
                    .padding(vertical = 4.dp),
            )
            if (showAdvanced) {
                Text(
                    text = if (fa) {
                        "اینها مستقیماً به CLI داده می‌شوند؛ فقط اگر کانفیگ مشکل دارد تغییر دهید. «پیش‌فرض» یعنی همان چیزی که کانفیگ می‌گوید."
                    } else {
                        "Passed straight to the CLI — tweak only when a config misbehaves. Blank/zero = profile default."
                    },
                    fontSize = 9.sp,
                    color = AimobixColors.TextSecondary,
                )
                SlipnetTextField(
                    label = if (fa) "حداکثر طول Qname ‏(--max-qname-len)" else "Max QNAME length (--max-qname-len)",
                    value = settings.maxQnameLen.takeIf { it > 0 }?.toString().orEmpty(),
                    placeholder = if (fa) "پیش‌فرض (≥۱۰)" else "default (≥10)",
                ) { persist(settings.copy(maxQnameLen = it.trim().toIntOrNull()?.coerceIn(10, 255) ?: 0)) }

                Text(
                    text = if (fa) "نوع رکورد VayDNS (--vaydns-record-type)" else "VayDNS record type (--vaydns-record-type)",
                    fontSize = 11.sp,
                    color = AimobixColors.TextSecondary,
                )
                SlipnetChipRow(
                    options = listOf(
                        "" to if (fa) "پیش‌فرض" else "Default",
                        "txt" to "txt", "cname" to "cname", "null" to "null",
                    ),
                    selected = settings.vaydnsRecordType,
                ) { persist(settings.copy(vaydnsRecordType = it)) }

                SlipnetTextField(
                    label = if (fa) "محدودیت RPS ‏(--vaydns-rps)" else "RPS limit (--vaydns-rps)",
                    value = settings.vaydnsRps.takeIf { it > 0.0 }?.toString().orEmpty(),
                    placeholder = "0",
                ) { persist(settings.copy(vaydnsRps = it.trim().toDoubleOrNull()?.coerceIn(0.0, 1000.0) ?: 0.0)) }

                SlipnetToggle(
                    title = if (fa) "سازگاری DNSTT (--vaydns-dnstt-compat)" else "DNSTT compatibility (--vaydns-dnstt-compat)",
                    subtitle = if (fa) "فرمت کوئری سازگار با DNSTT" else "Use DNSTT-compatible query format",
                    checked = settings.vaydnsDnsttCompat,
                ) { persist(settings.copy(vaydnsDnsttCompat = it)) }

                SlipnetTextField(
                    label = if (fa) "Idle timeout میلی‌ثانیه (--vaydns-idle-timeout)" else "Idle timeout ms (--vaydns-idle-timeout)",
                    value = settings.vaydnsIdleTimeout.takeIf { it > 0 }?.toString().orEmpty(),
                    placeholder = "0",
                ) { persist(settings.copy(vaydnsIdleTimeout = it.trim().toIntOrNull()?.coerceIn(0, 600000) ?: 0)) }

                SlipnetTextField(
                    label = if (fa) "Keepalive ثانیه (--vaydns-keepalive)" else "Keepalive s (--vaydns-keepalive)",
                    value = settings.vaydnsKeepalive.takeIf { it > 0 }?.toString().orEmpty(),
                    placeholder = "0",
                ) { persist(settings.copy(vaydnsKeepalive = it.trim().toIntOrNull()?.coerceIn(0, 3600) ?: 0)) }

                SlipnetTextField(
                    label = if (fa) "UDP timeout میلی‌ثانیه (--vaydns-udp-timeout)" else "UDP timeout ms (--vaydns-udp-timeout)",
                    value = settings.vaydnsUdpTimeout.takeIf { it > 0 }?.toString().orEmpty(),
                    placeholder = "0",
                ) { persist(settings.copy(vaydnsUdpTimeout = it.trim().toIntOrNull()?.coerceIn(0, 600000) ?: 0)) }

                SlipnetTextField(
                    label = if (fa) "حداکثر تعداد برچسب (--vaydns-max-labels)" else "Max labels (--vaydns-max-labels)",
                    value = settings.vaydnsMaxLabels.takeIf { it > 0 }?.toString().orEmpty(),
                    placeholder = "0",
                ) { persist(settings.copy(vaydnsMaxLabels = it.trim().toIntOrNull()?.coerceIn(0, 63) ?: 0)) }

                SlipnetTextField(
                    label = if (fa) "اندازه Client ID (--vaydns-client-id-size)" else "Client ID size (--vaydns-client-id-size)",
                    value = settings.vaydnsClientIdSize.takeIf { it > 0 }?.toString().orEmpty(),
                    placeholder = "0",
                ) { persist(settings.copy(vaydnsClientIdSize = it.trim().toIntOrNull()?.coerceIn(0, 64) ?: 0)) }
            }
        }
    }
}

private const val SlipnetEngineId = "slipnet"

@Composable
private fun SlipnetCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF141826).copy(alpha = 0.90f))
            .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
            .padding(horizontal = 13.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        content = content,
    )
}

@Composable
private fun SlipnetToggle(title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                text = title,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = AimobixColors.TextPrimary,
            )
            Text(
                text = subtitle,
                fontSize = 9.5.sp,
                color = AimobixColors.TextSecondary,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedTrackColor = AimobixColors.ConnectedGreen,
                uncheckedTrackColor = Color.White.copy(alpha = 0.14f),
            ),
        )
    }
}

@Composable
private fun SlipnetPasswordField(label: String, value: String, placeholder: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { raw ->
            // Keep only hex chars; the key is 64 hex chars (32 bytes).
            onValueChange(raw.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }.take(64))
        },
        label = { Text(label, fontSize = 10.5.sp) },
        placeholder = { Text(placeholder, fontSize = 11.sp, color = AimobixColors.TextSecondary) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
        ),
        modifier = Modifier.fillMaxWidth(),
        textStyle = androidx.compose.ui.text.TextStyle(
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            color = AimobixColors.TextPrimary,
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Color(0xFF60A5FA),
            unfocusedBorderColor = Color.White.copy(alpha = 0.18f),
            focusedTextColor = AimobixColors.TextPrimary,
            unfocusedTextColor = AimobixColors.TextPrimary,
            cursorColor = Color(0xFF60A5FA),
        ),
    )
    if (value.isNotBlank() && value.length != 64) {
        Text(
            text = "کلید باید دقیقاً ۶۴ حرف هگز باشد (${value.length}/۶۴)",
            fontSize = 9.5.sp,
            color = AimobixColors.AmberGold,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun SlipnetTextField(label: String, value: String, placeholder: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 10.5.sp) },
        placeholder = { Text(placeholder, fontSize = 11.sp, color = AimobixColors.TextSecondary) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        textStyle = androidx.compose.ui.text.TextStyle(
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            color = AimobixColors.TextPrimary,
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Color(0xFF60A5FA),
            unfocusedBorderColor = Color.White.copy(alpha = 0.18f),
            focusedTextColor = AimobixColors.TextPrimary,
            unfocusedTextColor = AimobixColors.TextPrimary,
            cursorColor = Color(0xFF60A5FA),
        ),
    )
}

@Composable
private fun <T> SlipnetChipRow(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            Text(
                text = label,
                fontSize = 10.5.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                color = if (isSelected) Color.Black else AimobixColors.TextPrimary,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (isSelected) AimobixColors.AmberGold
                        else Color.White.copy(alpha = 0.08f),
                    )
                    .clickable { onSelect(value) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}
