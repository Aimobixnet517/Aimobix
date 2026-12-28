package io.aimobix.vpn.ui.components

import androidx.compose.material3.TextButton
import io.aimobix.vpn.engine.tor.TorSocksProbe
import io.aimobix.vpn.engine.tor.TorTransportCheck
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.tor.TorBridgeCatalog
import io.aimobix.vpn.engine.tor.TorBridgeLines
import io.aimobix.vpn.engine.tor.TorBridgeReachability
import io.aimobix.vpn.engine.tor.TorBridgeTester
import io.aimobix.vpn.engine.tor.TorCountries
import io.aimobix.vpn.engine.tor.TorCountryControl
import io.aimobix.vpn.engine.tor.TorDnstt
import io.aimobix.vpn.engine.tor.TorGeoIp
import io.aimobix.vpn.engine.tor.TorHop
import io.aimobix.vpn.engine.tor.TorSettingsStore
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Protocol list, tested bridges with their countries, the live route, and exit countries. */
@Composable
internal fun TorSettingsPanel(language: AppLanguage, onChanged: () -> Unit, onReconnect: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fa = language == AppLanguage.FA
    val engine = remember { MethodRegistry.engineFor("tor") as? TorCountryControl }
    val initial = remember { TorSettingsStore.load(context) }
    var mode by remember { mutableStateOf(initial.mode) }
    var exitCountry by remember { mutableStateOf(initial.exitCountry) }
    var countries by remember { mutableStateOf(TorCountries.list(context)) }
    var testing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val pings = remember { mutableStateMapOf<String, Long>() }
    var bridges by remember { mutableStateOf(emptyList<Pair<TorBridgeLines.Bridge, Long>>()) }
    var finding by remember { mutableStateOf(false) }
    val checks = remember { mutableStateMapOf<String, String>() }
    var checking by remember { mutableStateOf<String?>(null) }
    var speed by remember { mutableStateOf("") }
    var bridgeMessage by remember { mutableStateOf("") }
    var pinned by remember { mutableStateOf(TorSettingsStore.pinned(context, initial.mode)) }
    var stableIp by remember { mutableStateOf(initial.stableIp) }
    val flags = remember { mutableStateMapOf<String, String>() }
    var route by remember { mutableStateOf(emptyList<TorHop>()) }
    var routeMessage by remember { mutableStateOf("") }
    var changingExit by remember { mutableStateOf(false) }
    var updated by remember { mutableStateOf(TorBridgeCatalog.updatedAt(context)) }
    val vpn by VpnStateBus.state.collectAsState()
    val connected = vpn.phase == ConnectionPhase.CONNECTED && vpn.activeMethodId == "tor"

    fun loadRoute() {
        val control = engine?.takeIf { it.isTorConnected } ?: return
        scope.launch {
            try {
                route = control.route()
                routeMessage = ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                routeMessage = e.message.orEmpty()
            }
        }
    }
    LaunchedEffect(connected) { if (connected) loadRoute() else route = emptyList() }

    fun newExit() {
        val control = engine?.takeIf { it.isTorConnected } ?: return
        changingExit = true
        scope.launch {
            try {
                control.newExit()
                route = control.route()
                routeMessage = ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                routeMessage = e.message.orEmpty()
            } finally {
                changingExit = false
            }
        }
    }

    fun check(item: String) {
        checking = item
        checks[item] = if (fa) "در حال تست…" else "Testing…"
        scope.launch {
            try {
                val found = TorTransportCheck.run(context, item)
                checks[item] = when {
                    found.reachable == 0 -> if (fa) "✗ چیزی در دسترس نیست (از ${found.tried})" else "✗ nothing reachable (of ${found.tried})"
                    else -> "✓ ${found.reachable}/${found.tried}" +
                        (if (fa) " در دسترس · " else " reachable · ") + "${found.fastestMs} ms"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                checks[item] = "✗ " + e.message.orEmpty()
            } finally {
                checking = null
            }
        }
    }

    fun measureSpeed() {
        val port = engine?.torSocksPort ?: return
        speed = "…"
        scope.launch {
            val kbps = withContext(Dispatchers.IO) { TorSocksProbe.speed(port) }
            speed = if (kbps == null) (if (fa) "✗ دانلود انجام نشد" else "✗ download failed")
                else "$kbps KB/s"
        }
    }

    fun findBridges(transport: String) {
        finding = true
        bridgeMessage = ""
        bridges = emptyList()
        scope.launch {
            try {
                // New bridges first; the saved list still works when no source answers.
                runCatching { TorBridgeCatalog.refresh(context, engine?.torSocksPort) }
                updated = TorBridgeCatalog.updatedAt(context)
                val candidates = TorBridgeCatalog.load(context).byTransport[transport].orEmpty()
                val found = if (transport == "dnstt") TorDnstt.usable(context, candidates, everyPair = true).take(20)
                    else TorBridgeTester.reachable(candidates.shuffled().take(150)).take(30)
                val addresses = found.mapNotNull { TorBridgeReachability.tcpEndpoint(it.first)?.address?.hostAddress }
                flags.putAll(withContext(Dispatchers.IO) { TorGeoIp.lookup(context, addresses) })
                if (mode == transport) {
                    bridges = found
                    if (found.isEmpty()) {
                        bridgeMessage = if (fa) "هیچ پل $transport از این شبکه در دسترس نبود."
                            else "No $transport bridge is reachable from this network."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                bridgeMessage = e.message.orEmpty()
            } finally {
                finding = false
            }
        }
    }

    fun pin(bridge: TorBridgeLines.Bridge?) {
        TorSettingsStore.setPinned(context, mode, bridge)
        pinned = bridge
        onChanged()
        bridgeMessage = if (fa) "پل در اتصال بعدی استفاده می‌شود." else "The bridge applies on the next connection."
    }

    fun save() {
        TorSettingsStore.save(context, TorSettingsStore.Settings(mode, initial.bridgeLines, exitCountry, stableIp))
        onChanged()
    }

    fun select(code: String) {
        exitCountry = code
        save()
        val control = engine?.takeIf { it.isTorConnected } ?: return
        scope.launch {
            message = try {
                control.applyExitCountry(code)
                route = control.route()
                if (fa) "کشور خروجی عوض شد." else "Exit country changed."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.message.orEmpty()
            }
        }
    }

    fun test() {
        val control = engine?.takeIf { it.isTorConnected }
        if (control == null) {
            message = if (fa) "برای تست پینگ، اول به Tor وصل شوید." else "Connect to Tor first to test countries."
            return
        }
        testing = true
        message = ""
        pings.clear()
        scope.launch {
            try {
                control.pingCountries(countries.map { it.first }) { code, time ->
                    scope.launch(Dispatchers.Main) { pings[code] = time ?: -1L }
                }
                countries = withContext(Dispatchers.IO) { TorCountries.list(context) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.message.orEmpty()
            } finally {
                testing = false
            }
        }
    }

    CompositionLocalProvider(LocalContentColor provides AimobixColors.TextPrimary) {
        Column(Modifier.fillMaxWidth()) {
            if (connected) {
                Text(if (fa) "مسیر فعلی" else "Current route", fontSize = 14.sp)
                Text(if (fa) "📱 شما" else "📱 You", fontSize = 12.sp)
                route.forEachIndexed { index, hop ->
                    val role = when (index) {
                        0 -> if (fa) "پل / ورودی" else "Bridge / entry"
                        route.lastIndex -> if (fa) "خروجی" else "Exit"
                        else -> if (fa) "میانی" else "Middle"
                    }
                    val country = if (hop.country.isNotEmpty()) TorCountries.label(hop.country, fa)
                        else if (fa) "🌐 کشور نامشخص" else "🌐 Country unknown"
                    Text("↓ $role: $country", fontSize = 12.sp, color = AimobixColors.ConnectedGreen)
                    Text(listOf(hop.name, hop.ip, hop.via).filter { it.isNotEmpty() }.joinToString(" · "), fontSize = 11.sp)
                }
                if (routeMessage.isNotBlank()) Text(routeMessage, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { loadRoute() }) { Text(if (fa) "به‌روزرسانی مسیر" else "Refresh route", fontSize = 11.sp) }
                    Button(enabled = !changingExit, onClick = { newExit() }) {
                        Text(if (changingExit) "…" else if (fa) "IP جدید" else "New IP", fontSize = 11.sp)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (fa) "IP ثابت" else "Keep the same IP", fontSize = 13.sp)
                    Text(
                        if (mode == "dnstt") {
                            if (fa) "در dnstt پشتیبانی نمی‌شود." else "Unavailable with dnstt."
                        } else if (fa) "در اتصال بعدی برای حفظ IP خروجی تلاش می‌شود. در dnstt در دسترس نیست."
                        else "Try to keep the exit IP on the next connection. Unavailable with dnstt.",
                        fontSize = 11.sp,
                    )
                }
                Switch(enabled = mode != "dnstt", checked = mode != "dnstt" && stableIp, onCheckedChange = { stableIp = it; save() })
            }
            Text(if (fa) "پروتکل" else "Protocol", fontSize = 14.sp)
            TorSettingsStore.modes.filter { it != TorSettingsStore.CUSTOM }.forEach { item ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).clickable {
                        if (mode == item) return@clickable
                        mode = item
                        bridges = emptyList()
                        bridgeMessage = ""
                        pinned = TorSettingsStore.pinned(context, item)
                        save()
                        message = if (fa) "پروتکل در اتصال بعدی اعمال می‌شود." else "Protocol applies on the next connection."
                    }.padding(vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = mode == item, onClick = null)
                    Column(Modifier.padding(start = 10.dp)) {
                        Text(protocolName(item, fa), fontSize = 13.sp)
                        Text(protocolHint(item, fa), fontSize = 11.sp)
                        checks[item]?.let { Text(it, fontSize = 11.sp, color = AimobixColors.ConnectedGreen) }
                    }
                }
                if (item != TorSettingsStore.AUTO) {
                    TextButton(enabled = checking == null, onClick = { check(item) }) {
                        Text(if (checking == item) "…" else if (fa) "تست" else "Test", fontSize = 11.sp)
                    }
                }
                }
            }
            Text(
                if (fa) "تست فقط می‌گوید سرورهای آن پروتکل از این اینترنت در دسترس‌اند؛ اتصال کامل را تضمین نمی‌کند."
                else "The test only says that protocol's servers are reachable on this network, not that a full connection will succeed.",
                fontSize = 10.sp,
            )
            if (connected) {
                Button(enabled = speed != "…", onClick = { measureSpeed() }) {
                    Text(if (fa) "تست سرعت Tor" else "Test Tor speed", fontSize = 11.sp)
                }
                if (speed.isNotEmpty()) Text(speed, fontSize = 12.sp)
            }
            if (connected) {
                Button(onClick = { onReconnect() }) {
                    Text(if (fa) "اتصال دوباره با تنظیمات جدید" else "Reconnect with these settings", fontSize = 11.sp)
                }
            }
            if (mode != TorSettingsStore.AUTO && mode != TorSettingsStore.DIRECT && mode != TorSettingsStore.CUSTOM) {
                val transport = mode
                Button(enabled = !finding, onClick = { findBridges(transport) }) {
                    Text(
                        if (finding) (if (fa) "در حال دریافت و تست پل‌ها…" else "Fetching and testing bridges…")
                        else (if (fa) "پیدا کردن پل سالم $transport" else "Find a working $transport bridge"),
                    )
                }
                val shown = pinned?.takeIf { p -> bridges.none { it.first.torrc == p.torrc } }
                val rows = listOf<Pair<TorBridgeLines.Bridge?, Long?>>(null to null) +
                    listOfNotNull(shown?.let { it to null }) + bridges
                rows.forEach { (bridge, time) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { pin(bridge) }.padding(vertical = 7.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val country = bridge?.let { TorBridgeReachability.tcpEndpoint(it)?.address?.hostAddress }
                            ?.let { flags[it] }?.let { TorCountries.label(it, fa) + " · " }.orEmpty()
                        val name = bridge?.let { country + TorBridgeTester.label(it) }
                            ?: if (fa) "انتخاب خودکار پل" else "Choose the bridge automatically"
                        Text((if (pinned?.torrc == bridge?.torrc) "●  " else "○  ") + name, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        if (time != null) Text("$time ms", fontSize = 12.sp, color = AimobixColors.ConnectedGreen)
                    }
                }
                if (bridgeMessage.isNotBlank()) Text(bridgeMessage, fontSize = 12.sp)
                updated?.let {
                    val time = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(it))
                    Text(if (fa) "آخرین به‌روزرسانی فهرست پل‌ها: $time" else "Bridge list last updated: $time", fontSize = 11.sp)
                }
            }
            Button(enabled = !testing, onClick = { test() }) {
                Text(
                    if (testing) (if (fa) "در حال تست… ${pings.size}/${countries.size}" else "Testing… ${pings.size}/${countries.size}")
                    else (if (fa) "تست پینگ کشورها" else "Test country ping"),
                )
            }
            if (message.isNotBlank()) Text(message, fontSize = 12.sp)
            val rows = listOf("" to null) + countries
            rows.forEach { (code, relays) ->
                Row(
                    Modifier.fillMaxWidth().clickable { select(code) }.padding(vertical = 9.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val name = if (code.isEmpty()) (if (fa) "🌐 خودکار (سریع‌ترین انتخاب Tor)" else "🌐 Automatic (Tor picks)")
                        else TorCountries.label(code, fa)
                    val servers = relays?.let { if (fa) " · $it سرور" else " · $it relays" }.orEmpty()
                    Text((if (exitCountry == code) "●  " else "○  ") + name + servers, fontSize = 13.sp)
                    val ping = pings[code]
                    if (ping != null) {
                        Text(
                            if (ping < 0) "✕" else "$ping ms",
                            fontSize = 12.sp,
                            color = if (ping < 0) AimobixColors.AmberGold else AimobixColors.ConnectedGreen,
                        )
                    }
                }
            }
        }
    }
}

private fun protocolName(mode: String, fa: Boolean): String = when (mode) {
    TorSettingsStore.AUTO -> if (fa) "خودکار (پیشنهادی)" else "Automatic (recommended)"
    TorSettingsStore.DIRECT -> if (fa) "مستقیم" else "Direct"
    else -> mode
}

private fun protocolHint(mode: String, fa: Boolean): String = when (mode) {
    TorSettingsStore.AUTO -> if (fa) "پروتکل‌ها را یکی‌یکی امتحان می‌کند" else "Tries the protocols one by one"
    TorSettingsStore.DIRECT -> if (fa) "سریع‌ترین، ولی در شبکه فیلترشده وصل نمی‌شود" else "Fastest, blocked on filtered networks"
    "obfs4" -> if (fa) "سرعت خوب، مقاومت خوب" else "Good speed and resistance"
    "webtunnel" -> if (fa) "شبیه وب‌سایت عادی، سرعت خوب" else "Looks like a website, good speed"
    "snowflake" -> if (fa) "پل‌های داوطلبانه، سرعت متغیر" else "Volunteer proxies, variable speed"
    "meek" -> if (fa) "از طریق CDN، کند" else "Through a CDN, slow"
    "dnstt" -> if (fa) "از طریق DNS، بسیار کند؛ فقط وقتی بقیه بسته‌اند" else "Over DNS, very slow; for when all else is blocked"
    else -> ""
}
