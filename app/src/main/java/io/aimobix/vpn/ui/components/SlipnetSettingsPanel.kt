package io.aimobix.vpn.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.engine.MethodRegistry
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
internal fun SlipnetSettingsPanel(language: AppLanguage, onChanged: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fa = language == AppLanguage.FA

    var settings by remember { mutableStateOf(SlipnetStore.loadSettings(context)) }
    var profiles by remember { mutableStateOf(SlipnetStore.loadProfiles(context)) }
    var syncing by remember { mutableStateOf(false) }
    var syncMessage by remember { mutableStateOf("") }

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
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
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

        // ---------- Profile picker ----------
        SlipnetCard {
            Text(
                text = if (fa) "کانفیگ‌ها (پروفایل‌ها)" else "Configs (profiles)",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.TextPrimary,
                modifier = Modifier.padding(bottom = 6.dp),
            )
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
                            (settings.selectedProfileId.isBlank() && profile == profiles.firstOrNull { it.isSupportedByCli }),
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
                        "کانفیگ‌های رمزنگاری‌شده (ENC) به کلید رمز بیلد نیاز دارند؛ اگر نسخهٔ شما بدون کلید " +
                            "ساخته شده باشد، این کانفیگ‌ها هنگام اتصال خطا می‌دهند و باید کانفیگ معمولی انتخاب کنید."
                    } else {
                        "Encrypted (ENC) configs need the build's decryption key; in a keyless build they " +
                            "fail at connect, so pick a plain config instead."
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

        // ---------- Connection overrides (CLI flags) ----------
        SlipnetCard {
            Text(
                text = if (fa) "تنظیمات اتصال" else "Connection settings",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.TextPrimary,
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
                placeholder = "1.1.1.1",
            ) { persist(settings.copy(dnsOverride = it.trim())) }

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
                    "Defaults to 512 per SlipNet's official guidance; try the others if a profile misbehaves.",
                },
                fontSize = 9.5.sp,
                color = AimobixColors.TextSecondary,
            )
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
        modifier = Modifier.fillMaxWidth(),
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
