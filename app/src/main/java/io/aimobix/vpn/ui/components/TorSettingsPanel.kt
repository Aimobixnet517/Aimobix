package io.aimobix.vpn.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.engine.tor.TorBridgeCatalog
import io.aimobix.vpn.engine.tor.TorSettingsStore
import io.aimobix.vpn.engine.tor.TorBridgeReachability
import io.aimobix.vpn.engine.tor.TorBridgeRanking
import io.aimobix.vpn.ui.theme.AimobixColors
import io.aimobix.vpn.model.AppLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

@Composable
internal fun TorSettingsPanel(language: AppLanguage, onChanged: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initial = remember { TorSettingsStore.load(context) }
    var mode by remember { mutableStateOf(initial.mode) }
    var lines by remember { mutableStateOf(initial.bridgeLines) }
    var exitCountry by remember { mutableStateOf(initial.exitCountry) }
    var countryMenu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var sources by remember { mutableStateOf("") }
    val fa = language == AppLanguage.FA
    var counts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var tests by remember { mutableStateOf<Map<String, TorBridgeReachability.Measurement>>(emptyMap()) }
    var catalog by remember { mutableStateOf<TorBridgeCatalog.Catalog?>(null) }
    var chosen by remember { mutableStateOf<String?>(null) }
    var bridgeFilter by remember { mutableStateOf<String?>(null) }
    var visibleBridges by remember { mutableStateOf(40) }
    LaunchedEffect(Unit) {
        runCatching { TorBridgeCatalog.load(context) }.onSuccess {
            catalog = it; sources = it.source; counts = it.byTransport.mapValues { entry -> entry.value.size }
        }
    }
    CompositionLocalProvider(LocalContentColor provides AimobixColors.TextPrimary) {
    Column(Modifier.fillMaxWidth()) {
        Text(if (fa) "حالت اتصال Tor" else "Tor connection mode", fontSize = 14.sp)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            TorSettingsStore.modes.forEach { item ->
                FilterChip(selected = mode == item, onClick = { mode = item },
                    label = { Text(item, fontSize = 11.sp) }, modifier = Modifier.padding(end = 5.dp))
            }
        }
        Text(if (fa) "کشور خروجی Tor (مستقل از پل ورودی)" else "Tor exit country (independent of entry bridge)", fontSize = 14.sp)
        Box {
            Button(onClick = { countryMenu = true }) {
                val name = if (exitCountry.isEmpty()) (if (fa) "خودکار" else "Automatic")
                    else java.util.Locale("", exitCountry).getDisplayCountry(if (fa) java.util.Locale("fa") else java.util.Locale.ENGLISH) + " ($exitCountry)"
                Text(name)
            }
            DropdownMenu(expanded = countryMenu, onDismissRequest = { countryMenu = false }) {
                DropdownMenuItem(text = { Text(if (fa) "خودکار" else "Automatic") }, onClick = { exitCountry = ""; countryMenu = false })
                java.util.Locale.getISOCountries().sortedBy {
                    java.util.Locale("", it).getDisplayCountry(if (fa) java.util.Locale("fa") else java.util.Locale.ENGLISH)
                }.forEach { code ->
                    DropdownMenuItem(text = { Text(java.util.Locale("", code).getDisplayCountry(if (fa) java.util.Locale("fa") else java.util.Locale.ENGLISH) + " ($code)") },
                        onClick = { exitCountry = code; countryMenu = false })
                }
            }
        }
        Text(if (fa) "محدودکردن کشور می‌تواند اتصال و ناشناسی را کاهش دهد؛ وجود خروجی یا تطابق مکان IP تضمین نمی‌شود."
             else "Choosing a country can reduce connectivity and anonymity; availability and IP geolocation are not guaranteed.", fontSize = 11.sp)
        if (mode == TorSettingsStore.CUSTOM) {
            OutlinedTextField(value = lines, onValueChange = { if (it.length <= 100_000) lines = it },
                modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 6,
                label = { Text(if (fa) "پل‌ها، هر خط یک پل" else "Bridges, one per line") })
        }
        Spacer(Modifier.height(8.dp))
        Button(onClick = {
            try {
                TorSettingsStore.save(context, TorSettingsStore.Settings(mode, lines, exitCountry))
                message = if (fa) "ذخیره شد؛ تغییرات با اتصال بعدی اعمال می‌شوند." else "Saved; changes apply on the next connection."
                onChanged()
            } catch (e: Exception) { message = e.message ?: "Invalid bridges" }
        }) { Text(if (fa) "ذخیره" else "Save") }
        Text(if (fa) "حالت خودکار به‌ترتیب پل‌های obfs4، Snowflake، WebTunnel، meek و dnstt را امتحان می‌کند؛ اتصال مستقیم فقط با انتخاب شماست."
             else "Auto tries obfs4, Snowflake, WebTunnel, meek and dnstt; direct Tor is used only when selected.", fontSize = 11.sp)
        Text(if (fa) "به‌روزرسانی زیر از مسیر فعلی برنامه استفاده می‌کند و ممکن است مستقیماً به منابع وصل شود."
             else "Bridge refresh uses the app's current network route and may contact sources directly.", fontSize = 11.sp)
        Button(enabled = !busy, onClick = {
            busy = true
            message = if (fa) "در حال دریافت پل‌ها از منابع…" else "Fetching bridge sources…"
            scope.launch {
                try {
                    val result = TorBridgeCatalog.refresh(context)
                    catalog = result.catalog
                    sources = result.catalog.source
                    counts = result.catalog.byTransport.mapValues { it.value.size }
                    message = if (fa) "در حال تست دسترسی پل‌ها…" else "Testing bridge reachability…"
                    if (result.updatedSources > 0) {
                        tests = TorBridgeReachability.checkDetailed(result.catalog)
                        withContext(Dispatchers.IO) { TorBridgeRanking.save(context, tests) }
                    }
                    message = when {
                        result.updatedSources == 0 -> if (fa) "به‌روزرسانی ناموفق بود؛ پل‌های قبلی حفظ شدند." else "Refresh failed; previous bridges kept."
                        !result.changed -> if (fa) "${result.updatedSources} منبع بررسی شد؛ پل جدیدی وجود نداشت." else "${result.updatedSources} sources checked; no bridge changes."
                        else -> { onChanged(); if (fa) "پل‌ها از ${result.updatedSources} منبع تغییر کردند." else "Bridges changed from ${result.updatedSources} sources." }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = e.message ?: "Bridge refresh failed" }
                finally { busy = false }
            }
        }) { Text(if (busy) "…" else if (fa) "به‌روزرسانی پل‌ها" else "Refresh bridges") }
        Button(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                try {
                    val current = TorBridgeCatalog.load(context)
                    catalog = current
                    message = if (fa) "در حال تست دسترسی پل‌ها…" else "Testing bridge reachability…"
                    tests = TorBridgeReachability.checkDetailed(current)
                    withContext(Dispatchers.IO) { TorBridgeRanking.save(context, tests) }
                    message = if (fa) "تست دسترسی TCP پایان یافت." else "TCP reachability test finished."
                }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = e.message ?: "Bridge test failed" }
                finally { busy = false }
            }
        }) { Text(if (fa) "تست دسترسی پل‌ها" else "Test bridge reachability") }
        Text(if (fa) "تست فقط دسترسی TCP به پل‌های دارای IP واقعی را می‌سنجد، نه اتصال کامل Tor؛ سایر پل‌ها تست نشده‌اند. آزمون از مسیر فعلی شبکه انجام می‌شود."
             else "This checks TCP reachability only, not a complete Tor connection; other bridges are untested. Probes use the current network route.", fontSize = 12.sp)
        Button(enabled = !busy, onClick = {
            TorSettingsStore.save(context, TorSettingsStore.Settings(TorSettingsStore.AUTO, lines, exitCountry))
            mode = TorSettingsStore.AUTO
            chosen = null
            onChanged()
            message = if (fa) "انتخاب خودکار ذخیره شد." else "Automatic selection saved."
        }) { Text(if (fa) "انتخاب خودکار" else "Automatic selection") }
        Text(if (fa) "پل‌ها — برای انتخاب، یک ردیف را بزنید و تأیید کنید" else "Bridges — select a row and confirm", fontSize = 13.sp)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            listOf<String?>(null, "obfs4", "webtunnel", "snowflake", "meek", "dnstt").forEach { filter ->
                FilterChip(selected = bridgeFilter == filter, onClick = { bridgeFilter = filter; visibleBridges = 40 },
                    label = { Text(filter ?: if (fa) "همه" else "All", fontSize = 11.sp) }, modifier = Modifier.padding(end = 5.dp))
            }
        }
        val rows = catalog?.byTransport.orEmpty().flatMap { (protocol, bridges) -> bridges.map { protocol to it } }
            .filter { bridgeFilter == null || it.first == bridgeFilter }
        rows.take(visibleBridges).forEachIndexed { index, (protocol, bridge) ->
            val result = tests[bridge.torrc]
            val measured = when {
                result == null || !result.tested -> if (fa) "تست نشده" else "untested"
                result.latencyMs == null -> if (fa) "در دسترس نیست" else "unreachable"
                else -> "TCP ${result.latencyMs} ms"
            }
            val endpoint = bridge.torrc.split(' ').getOrNull(2).orEmpty()
            val marker = if (chosen == bridge.torrc) "●" else "○"
            Text("$marker ${index + 1} · $protocol · $endpoint · $measured",
                modifier = Modifier.fillMaxWidth().clickable { chosen = bridge.torrc }.padding(vertical = 6.dp),
                color = AimobixColors.TextPrimary, fontSize = 12.sp)
        }
        if (rows.size > visibleBridges) {
            Button(onClick = { visibleBridges += 40 }) {
                Text(if (fa) "نمایش بیشتر (${rows.size - visibleBridges})" else "Show more (${rows.size - visibleBridges})")
            }
        }
        Button(enabled = !busy && chosen != null, onClick = {
            val selection = chosen ?: return@Button
            TorSettingsStore.save(context, TorSettingsStore.Settings(TorSettingsStore.CUSTOM, selection, exitCountry))
            lines = selection
            mode = TorSettingsStore.CUSTOM
            onChanged()
            message = if (fa) "پل انتخاب شد؛ در اتصال بعدی اعمال می‌شود." else "Bridge selected for the next connection."
        }) { Text(if (fa) "تأیید پل" else "Confirm bridge") }
        Text(if (fa) "منابع: $sources؛ فهرست‌های مردمی رسمی نیستند و آزمون TCP موفقیت Tor را ثابت نمی‌کند." else "Sources: $sources; community lists are unofficial and TCP reachability does not prove a Tor connection.", fontSize = 12.sp)
        Text(counts.entries.joinToString(" · ") { "${it.key}: ${it.value}" }, fontSize = 12.sp)
        Text(if (fa) "Tor آزمایشی است و هنوز روی دستگاه تأیید نشده است. ترافیک خود Aimobix خارج از تونل است؛ UDP غیر DNS پشتیبانی نمی‌شود. فیلتر تبلیغات و DNS سفارشی در Tor اعمال نمی‌شوند. اتصال و سرعت به شبکه و پل بستگی دارند."
             else "Tor is experimental and has not yet been verified on a device. Aimobix itself bypasses the tunnel; non-DNS UDP is unsupported. Ad blocking and custom DNS are not applied to Tor. Reachability and speed vary by bridge and network.", fontSize = 11.sp)
        if (message.isNotBlank()) Text(message, fontSize = 12.sp)
    }
    }
}
