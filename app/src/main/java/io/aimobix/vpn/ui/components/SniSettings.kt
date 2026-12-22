package io.aimobix.vpn.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.engine.proton.ProtonStore
import io.aimobix.vpn.engine.sni.SniProbe
import io.aimobix.vpn.engine.sni.SniShield
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The body of the SNI section in Settings: switch, name, strategy and the per-method test. */
@Composable
fun SniSettingsContent(isFa: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf(SniShield.load(context)) }
    var draft by remember { mutableStateOf(settings.sni) }
    var testing by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<SniProbe.Report?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var testedSni by remember { mutableStateOf("") }
    // One line of result beside each button that was tested, keyed by name or technique.
    val outcomes = remember { mutableStateMapOf<String, String>() }

    fun t(fa: String, en: String) = if (isFa) fa else en
    fun update(next: SniShield.Settings) {
        settings = next
        SniShield.save(context, next)
    }
    fun choose(sni: String) {
        draft = sni
        report = null
        update(settings.copy(sni = sni))
    }

    suspend fun protonServers(): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            ProtonStore.init(context)
            ProtonStore.getServers().map { it.entryIp }.filter { it.isNotBlank() }.distinct()
        }.getOrDefault(emptyList())
    }

    fun summary(result: SniProbe.Report): String {
        val name = if (result.name != null) t("✓ نام باز است", "✓ name open") else t("✗ نام مسدود است", "✗ name blocked")
        return name + result.results.joinToString("") {
            val method = when (it.method) { "tor" -> "Tor"; "mozilla" -> "Mozilla"; else -> "Proton" }
            " · $method ${if (it.with != null) "✓ ${it.with}ms" else "✗"}"
        }
    }

    /** Tests one name with [strategies]; [key] is the button the result is shown beside. */
    fun test(key: String, sni: String, strategies: List<SniShield.Strategy>, apply: Boolean) {
        testing = true
        failure = null
        outcomes[key] = t("در حال تست…", "Testing…")
        scope.launch {
            runCatching { SniProbe.run(context, sni, protonServers(), strategies) }
                .onSuccess { result ->
                    outcomes[key] = summary(result)
                    if (apply) {
                        report = result
                        testedSni = sni
                        result.strategy?.let { update(settings.copy(strategy = it)) }
                    }
                    AppLog.info(LogCategory.NET, "SNI test $sni · ${strategies.joinToString(",") { it.id }} · " +
                        "name=${result.name} · " + result.results.joinToString(" · ") { "${it.method}: ${it.without} → ${it.with}" })
                }
                .onFailure {
                    outcomes.remove(key)
                    failure = it.message
                }
            testing = false
        }
    }

    @Composable
    fun chip(label: String, selected: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
        Text(
            text = label,
            fontSize = 11.sp,
            textAlign = TextAlign.Center,
            color = if (selected) AimobixColors.AmberGold else AimobixColors.TextPrimary,
            modifier = modifier
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White.copy(alpha = if (selected) 0.18f else 0.07f))
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 9.dp),
        )
    }

    @Composable
    fun note(text: String) = Text(text = text, fontSize = 10.5.sp, lineHeight = 15.sp, color = AimobixColors.TextSecondary)

    Column(verticalArrangement = Arrangement.spacedBy(9.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(t("روشن کردن ضدفیلتر SNI", "Use SNI protection"), fontSize = 13.sp, color = AimobixColors.TextPrimary)
            Switch(checked = settings.enabled, onCheckedChange = { update(settings.copy(enabled = it)) })
        }
        note(t("از اتصال بعدی اعمال می‌شود و چیزی را خراب نمی‌کند: Tor اول بدون تغییر وصل می‌شود و فقط اگر قطع شد SNI را به کار می‌برد؛ Proton و Mozilla فقط نامی را استفاده می‌کنند که تست آن موفق بوده.",
            "Applies from the next connection and is made not to break anything: Tor connects untouched first and reshapes only when cut off; Proton and Mozilla use only a name that passed the test."))
        SniShield.SUGGESTIONS.forEach { suggestion ->
            val kind = if (suggestion.iranian) t("ایرانی", "Iranian") else t("خارجی", "Foreign")
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                chip("$kind: ${suggestion.sni}", settings.sni == suggestion.sni, Modifier.weight(1f)) { choose(suggestion.sni) }
                chip(t("تست", "Test"), false, enabled = !testing) {
                    test(suggestion.sni, suggestion.sni, listOf(settings.strategy), apply = false)
                }
            }
            outcomes[suggestion.sni]?.let { note(it) }
        }
        BasicTextField(
            value = draft,
            onValueChange = { value ->
                draft = value
                SniShield.cleanSni(value)?.let { report = null; update(settings.copy(sni = it)) }
            },
            singleLine = true,
            textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 12.sp, textDirection = TextDirection.Ltr),
            cursorBrush = SolidColor(AimobixColors.AmberGold),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White.copy(alpha = 0.07f))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        )
        if (SniShield.cleanSni(draft) == null) note(t("نام دامنه معتبر نیست.", "Not a valid host name."))
        chip(t("تست همین نام", "Test this name"), false, Modifier.fillMaxWidth(),
            enabled = !testing && SniShield.cleanSni(draft) != null) {
            test("custom", settings.sni, listOf(settings.strategy), apply = false)
        }
        outcomes["custom"]?.let { note(it) }
        note(t("روش‌ها (هر کدام را جدا تست کنید، یا بگذارید تست کلی بهترین را انتخاب کند):",
            "Techniques (test each one, or let the full test pick the best):"))
        SniShield.Strategy.entries.forEach { strategy ->
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                chip(strategy.id, settings.strategy == strategy, Modifier.weight(1f)) { update(settings.copy(strategy = strategy)) }
                chip(t("تست", "Test"), false, enabled = !testing) {
                    test("strategy-${strategy.id}", settings.sni, listOf(strategy), apply = false)
                }
            }
            outcomes["strategy-${strategy.id}"]?.let { note(it) }
        }
        chip(
            if (testing) t("در حال تست…", "Testing…") else t("تست کلی و انتخاب بهترین روش", "Full test and pick the best technique"),
            selected = true,
            modifier = Modifier.fillMaxWidth(),
            enabled = !testing && SniShield.cleanSni(draft) != null,
        ) {
            report = null
            test("all", settings.sni, SniShield.Strategy.entries, apply = true)
        }
        outcomes["all"]?.let { note(it) }
        failure?.let { note(t("تست انجام نشد: ", "Test failed: ") + it) }
        report?.let { result ->
            fun show(time: Long?) = if (time == null) "✗" else "✓ $time ms"
            note(testedSni + if (result.name != null) t(" از این شبکه باز است.", " is reachable from this network.")
                else t(" از این شبکه مسدود است؛ نام دیگری انتخاب کنید.", " is blocked on this network; pick another name."))
            result.results.forEach {
                val name = when (it.method) { "tor" -> "Tor"; "mozilla" -> "Mozilla"; else -> "Proton" }
                Text(
                    "$name — ${t("بدون", "off")}: ${show(it.without)}   ${t("با SNI", "on")}: ${show(it.with)}",
                    fontSize = 11.5.sp,
                    color = if (it.with != null) AimobixColors.ConnectedGreen else AimobixColors.TextSecondary,
                )
            }
            if (result.results.none { it.method == "proton" }) {
                note(t("Proton: برای تست، اول وارد حساب شوید تا فهرست سرورها دریافت شود.", "Proton: sign in first so there is a server list to test."))
            }
            note(t("Lantern: هسته آن SNI را خودش انتخاب می‌کند و این تنظیم روی آن اثری ندارد.",
                "Lantern: its core chooses its own names; this setting does not affect it."))
        }
        note(t("Tor: روی direct، webtunnel، meek و snowflake اثر دارد؛ obfs4 و dnstt از SNI استفاده نمی‌کنند. تست فقط دست‌دادن TLS با سرورهاست، نه اتصال کامل.",
            "Tor: affects direct, webtunnel, meek and snowflake; obfs4 and dnstt have no SNI. The test is a TLS handshake with the servers, not a full connection."))
    }
}
