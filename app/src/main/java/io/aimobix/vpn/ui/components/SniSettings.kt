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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import io.aimobix.vpn.engine.sni.SniProbe
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.engine.sni.SniTester
import io.aimobix.vpn.engine.sni.SniShield
import io.aimobix.vpn.ui.theme.AimobixColors

/** The body of the SNI section in Settings: switch, name, strategy and the per-method test. */
@Composable
fun SniSettingsContent(isFa: Boolean) {
    val context = LocalContext.current
    var settings by remember { mutableStateOf(SniShield.load(context)) }
    var draft by remember { mutableStateOf(settings.sni) }
    val tester by SniTester.state.collectAsState()
    val connected = VpnStateBus.state.collectAsState().value.phase == ConnectionPhase.CONNECTED
    val testing = tester.running != null

    fun t(fa: String, en: String) = if (isFa) fa else en
    fun update(next: SniShield.Settings) {
        settings = next
        SniShield.save(context, next)
    }
    fun choose(sni: String) {
        draft = sni
        update(settings.copy(sni = sni))
    }
    // The full test saves the best technique; show it once it has.
    LaunchedEffect(tester.outcomes["all"]) { settings = SniShield.load(context) }

    fun summary(result: SniProbe.Report): String {
        val name = if (result.name != null) t("✓ نام باز است", "✓ name open") else t("✗ نام مسدود است", "✗ name blocked")
        return name + result.results.joinToString("") {
            val method = when (it.method) { "tor" -> "Tor"; "mozilla" -> "Mozilla"; else -> "Proton" }
            " · $method ${if (it.with != null) "✓ ${it.with}ms" else "✗"}"
        }
    }

    /** What to print under the button [key]: progress while it runs, then its result. */
    fun line(key: String): String? {
        if (tester.running == key) {
            return if (tester.step == SniProbe.Step.DIRECT) t("مرحلهٔ ۱ از ۲: تست بدون SNI… (تا ۱۵ ثانیه)", "Step 1 of 2: without SNI… (up to 15 s)")
            else t("مرحلهٔ ۲ از ۲: تست با SNI… (تا ۱۵ ثانیه)", "Step 2 of 2: with SNI… (up to 15 s)")
        }
        val outcome = tester.outcomes[key] ?: return null
        return outcome.report?.let { "${outcome.sni}: ${summary(it)}" }
            ?: (t("تست انجام نشد: ", "Test failed: ") + outcome.error)
    }

    fun test(key: String, sni: String, strategies: List<SniShield.Strategy>, apply: Boolean) =
        SniTester.start(context, key, sni, strategies, apply)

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
        note(t("از اتصال بعدی اعمال می‌شود و چیزی را خراب نمی‌کند: Tor اول بدون تغییر وصل می‌شود و اگر قطع شد همهٔ روش‌های SNI را به‌ترتیب امتحان می‌کند؛ Proton و Mozilla فقط نامی را استفاده می‌کنند که تست آن موفق بوده.",
            "Applies from the next connection and is made not to break anything: Tor connects untouched first and, when cut off, tries every technique in turn; Proton and Mozilla use only a name that passed the test."))
        if (connected) {
            note(t("الان وصل هستید: برای نتیجهٔ درست، اول قطع کنید و بعد تست بگیرید.",
                "You are connected: disconnect first, or the test does not measure your own network."))
        }
        SniShield.SUGGESTIONS.forEach { suggestion ->
            val kind = if (suggestion.iranian) t("ایرانی", "Iranian") else t("خارجی", "Foreign")
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                chip("$kind: ${suggestion.sni}", settings.sni == suggestion.sni, Modifier.weight(1f)) { choose(suggestion.sni) }
                chip(t("تست", "Test"), false, enabled = !testing) {
                    test(suggestion.sni, suggestion.sni, listOf(settings.strategy), apply = false)
                }
            }
            line(suggestion.sni)?.let { note(it) }
        }
        BasicTextField(
            value = draft,
            onValueChange = { value ->
                draft = value
                SniShield.cleanSni(value)?.let { update(settings.copy(sni = it)) }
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
        line("custom")?.let { note(it) }
        note(t("روش‌ها (هر کدام را جدا تست کنید، یا بگذارید تست کلی بهترین را انتخاب کند):",
            "Techniques (test each one, or let the full test pick the best):"))
        SniShield.Strategy.entries.forEach { strategy ->
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                chip(strategy.id, settings.strategy == strategy, Modifier.weight(1f)) { update(settings.copy(strategy = strategy)) }
                chip(t("تست", "Test"), false, enabled = !testing) {
                    test("strategy-${strategy.id}", settings.sni, listOf(strategy), apply = false)
                }
            }
            line("strategy-${strategy.id}")?.let { note(it) }
        }
        chip(
            if (tester.running == "all") t("در حال تست…", "Testing…") else t("تست کلی و انتخاب بهترین روش", "Full test and pick the best technique"),
            selected = true,
            modifier = Modifier.fillMaxWidth(),
            enabled = !testing && SniShield.cleanSni(draft) != null,
        ) {
            test("all", settings.sni, SniShield.Strategy.entries, apply = true)
        }
        line("all")?.let { note(it) }
        tester.outcomes["all"]?.takeIf { tester.running != "all" }?.let { outcome ->
            val result = outcome.report ?: return@let
            fun show(time: Long?) = if (time == null) "✗" else "✓ $time ms"
            note(outcome.sni + if (result.name != null) t(" از این شبکه باز است.", " is reachable from this network.")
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
