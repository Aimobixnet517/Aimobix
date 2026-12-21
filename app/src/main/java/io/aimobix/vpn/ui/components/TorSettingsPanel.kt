package io.aimobix.vpn.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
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
import io.aimobix.vpn.engine.tor.TorProgress
import io.aimobix.vpn.engine.tor.TorBridgeReachability
import io.aimobix.vpn.ui.theme.AimobixColors
import io.aimobix.vpn.model.AppLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun TorSettingsPanel(language: AppLanguage, onChanged: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initial = remember { TorSettingsStore.load(context) }
    var mode by remember { mutableStateOf(initial.mode) }
    var lines by remember { mutableStateOf(initial.bridgeLines) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var sources by remember { mutableStateOf("") }
    val fa = language == AppLanguage.FA
    val progress by TorProgress.entries.collectAsState()
    var counts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var tests by remember { mutableStateOf<Map<String, TorBridgeReachability.Counts>>(emptyMap()) }
    LaunchedEffect(Unit) {
        runCatching { TorBridgeCatalog.load(context) }.onSuccess { sources = it.source; counts = it.byTransport.mapValues { entry -> entry.value.size } }
    }
    CompositionLocalProvider(LocalContentColor provides AimobixColors.TextPrimary) {
    Column(Modifier.fillMaxWidth()) {
        Text(if (fa) "حالت اتصال Tor" else "Tor connection mode", fontSize = 14.sp)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            TorSettingsStore.modes.forEach { item ->
                FilterChip(selected = mode == item, onClick = { mode = item },
                    label = { Text(item + (progress[item]?.let { " ${it.percent}%" } ?: " —"), fontSize = 11.sp) }, modifier = Modifier.padding(end = 5.dp))
            }
        }
        if (progress.isNotEmpty()) {
            Text(if (fa) "درصد، پیشرفت اتصال Tor است؛ احتمال موفقیت نیست." else "Percent is Tor bootstrap progress, not a success probability.", fontSize = 12.sp)
            progress.forEach { (protocol, entry) ->
                Text("$protocol: ${entry.percent}% · ${entry.status}", fontSize = 12.sp)
            }
        }
        if (mode == TorSettingsStore.CUSTOM) {
            OutlinedTextField(value = lines, onValueChange = { if (it.length <= 100_000) lines = it },
                modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 6,
                label = { Text(if (fa) "پل‌ها، هر خط یک پل" else "Bridges, one per line") })
        }
        Spacer(Modifier.height(8.dp))
        Button(onClick = {
            try {
                TorSettingsStore.save(context, TorSettingsStore.Settings(mode, lines))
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
            scope.launch {
                try {
                    val result = TorBridgeCatalog.refresh(context)
                    sources = result.catalog.source
                    counts = result.catalog.byTransport.mapValues { it.value.size }
                    if (result.updatedSources > 0) tests = TorBridgeReachability.check(result.catalog)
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
                try { tests = TorBridgeReachability.check(TorBridgeCatalog.load(context)) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = e.message ?: "Bridge test failed" }
                finally { busy = false }
            }
        }) { Text(if (fa) "تست دسترسی پل‌ها" else "Test bridge reachability") }
        Text(if (fa) "تست فقط دسترسی TCP به پل‌های دارای IP واقعی را می‌سنجد، نه اتصال کامل Tor؛ سایر پل‌ها تست نشده‌اند. آزمون از مسیر فعلی شبکه انجام می‌شود."
             else "This checks TCP reachability only, not a complete Tor connection; other bridges are untested. Probes use the current network route.", fontSize = 12.sp)
        tests.forEach { (protocol, result) ->
            Text("$protocol: ${result.reachable}/${result.tested} TCP · ${result.skipped} " + if (fa) "تست‌نشده" else "untested", fontSize = 12.sp)
        }
        Text(if (fa) "منبع: $sources" else "Source: $sources", fontSize = 12.sp)
        Text(counts.entries.joinToString(" · ") { "${it.key}: ${it.value}" }, fontSize = 12.sp)
        Text(if (fa) "Tor آزمایشی است و هنوز روی دستگاه تأیید نشده است. ترافیک خود Aimobix خارج از تونل است؛ UDP غیر DNS پشتیبانی نمی‌شود. فیلتر تبلیغات و DNS سفارشی در Tor اعمال نمی‌شوند. اتصال و سرعت به شبکه و پل بستگی دارند."
             else "Tor is experimental and has not yet been verified on a device. Aimobix itself bypasses the tunnel; non-DNS UDP is unsupported. Ad blocking and custom DNS are not applied to Tor. Reachability and speed vary by bridge and network.", fontSize = 11.sp)
        if (message.isNotBlank()) Text(message, fontSize = 12.sp)
    }
    }
}
