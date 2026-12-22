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
        note(t("از اتصال بعدی اعمال می‌شود.", "Applies from the next connection."))
        SniShield.SUGGESTIONS.forEach { suggestion ->
            val kind = if (suggestion.iranian) t("پیشنهاد ایرانی", "Iranian suggestion") else t("پیشنهاد خارجی", "Foreign suggestion")
            chip("$kind: ${suggestion.sni}", settings.sni == suggestion.sni, Modifier.fillMaxWidth()) { choose(suggestion.sni) }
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
        note(t("روش (دکمه تست بهترین را خودش انتخاب می‌کند):", "Technique (the test picks the best one):"))
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
            SniShield.Strategy.entries.forEach { strategy ->
                chip(strategy.id, settings.strategy == strategy, Modifier.weight(1f)) { update(settings.copy(strategy = strategy)) }
            }
        }
        chip(
            if (testing) t("در حال تست… (تا یک دقیقه)", "Testing… (up to a minute)") else t("تست روی همه روش‌ها", "Test on every method"),
            selected = true,
            modifier = Modifier.fillMaxWidth(),
            enabled = !testing && SniShield.cleanSni(draft) != null,
        ) {
            testing = true
            report = null
            failure = null
            val sni = settings.sni
            scope.launch {
                runCatching {
                    val proton = withContext(Dispatchers.IO) {
                        runCatching {
                            ProtonStore.init(context)
                            ProtonStore.getServers().map { it.entryIp }.filter { it.isNotBlank() }.distinct()
                        }.getOrDefault(emptyList())
                    }
                    SniProbe.run(context, sni, proton)
                }.onSuccess { result ->
                    report = result
                    result.strategy?.let { update(settings.copy(strategy = it)) }
                    AppLog.info(LogCategory.NET, "SNI test $sni · best=${result.strategy?.id} · " +
                        result.results.joinToString(" · ") { "${it.method}: ${it.without} → ${it.with}" })
                }.onFailure { failure = it.message }
                testing = false
            }
        }
        failure?.let { note(t("تست انجام نشد: ", "Test failed: ") + it) }
        report?.let { result ->
            fun show(time: Long?) = if (time == null) "✗" else "✓ $time ms"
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
