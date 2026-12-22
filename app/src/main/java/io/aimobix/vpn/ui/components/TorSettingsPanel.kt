package io.aimobix.vpn.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import io.aimobix.vpn.engine.tor.TorCountries
import io.aimobix.vpn.engine.tor.TorCountryControl
import io.aimobix.vpn.engine.tor.TorSettingsStore
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Transport chips and the exit-country list. Bridges are managed automatically by the engine. */
@Composable
internal fun TorSettingsPanel(language: AppLanguage, onChanged: () -> Unit) {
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

    fun save() {
        TorSettingsStore.save(context, TorSettingsStore.Settings(mode, initial.bridgeLines, exitCountry))
        onChanged()
    }

    fun select(code: String) {
        exitCountry = code
        save()
        val control = engine?.takeIf { it.isTorConnected } ?: return
        scope.launch {
            message = try {
                control.applyExitCountry(code)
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
            val modes = TorSettingsStore.modes.filter { it != TorSettingsStore.CUSTOM }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                modes.forEach { item ->
                    FilterChip(
                        selected = mode == item,
                        onClick = {
                            mode = item
                            save()
                            message = if (fa) "پروتکل در اتصال بعدی اعمال می‌شود." else "Protocol applies on the next connection."
                        },
                        label = { Text(if (item == TorSettingsStore.AUTO && fa) "خودکار" else item, fontSize = 11.sp) },
                        modifier = Modifier.padding(end = 5.dp),
                    )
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
