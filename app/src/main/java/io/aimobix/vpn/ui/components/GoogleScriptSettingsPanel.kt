package io.aimobix.vpn.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import io.aimobix.vpn.engine.googlescript.GoogleCa
import io.aimobix.vpn.engine.googlescript.GoogleIpScanner
import io.aimobix.vpn.engine.googlescript.RelayClient
import io.aimobix.vpn.engine.googlescript.GoogleScriptStore
import io.aimobix.vpn.engine.googlescript.RelayResult
import io.aimobix.vpn.engine.googlescript.RelayScript
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * تنظیمات متد «گوگل اسکریپت» — رلهٔ شخصی کاربر در گوگل اپز اسکریپت.
 * همه‌چیز همین‌جا: افزودن/تست/حذف رله، اسکن آی‌پی‌های پاسخ‌گوی گوگل روی
 * همین اینترنتِ کاربر، نصب گواهی CA، و راهنمای گام‌به‌گام تا لحظهٔ اتصال.
 */
@Composable
internal fun GoogleScriptSettingsPanel(
    language: AppLanguage,
    onChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // State is intentionally re-read from the store on every user action via `tick`.
    var tick by remember { mutableStateOf(0) }
    fun refresh(changed: Boolean = true) { tick++; if (changed) onChanged() }

    val relays = remember(tick) { GoogleScriptStore.relays(context) }
    val hybrid = remember(tick) { GoogleScriptStore.hybrid(context) }
    val standard = remember(tick) { GoogleScriptStore.standardHttps(context) }
    val frontDomain = remember(tick) { GoogleScriptStore.frontDomain(context) }
    val pinnedIp = remember(tick) { GoogleScriptStore.pinnedIp(context) }
    val lastScan = remember(tick) { GoogleScriptStore.lastScanMs(context) }

    var pinnedDraft by remember(pinnedIp) { mutableStateOf(pinnedIp) }
    var frontDraft by remember(frontDomain) { mutableStateOf(frontDomain) }
    var frontResult by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var scanProgress by remember { mutableStateOf("") }
    var scanFound by remember { mutableStateOf(-1) }
    var addOpen by remember { mutableStateOf(false) }
    var wizardOpen by remember { mutableStateOf(false) }
    var caHealth by remember { mutableStateOf("در حال بررسی گواهی…") }
    val relayTest = remember { mutableStateMapOf<String, String>() }
    var testingId by remember { mutableStateOf("") }
    LaunchedEffect(standard, frontDomain, pinnedIp) { relayTest.clear() }

    val dateFmt = remember { SimpleDateFormat("MM/dd HH:mm", Locale.US) }

    var caRevision by remember { mutableStateOf(0) }
    var confirmRepair by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        caRevision++
        onPauseOrDispose { }
    }
    LaunchedEffect(caRevision, hybrid) {
        if (!hybrid) caHealth = withContext(Dispatchers.IO) { GoogleCa.describeHealth(context) }
    }
    val exportCa = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-x509-ca-cert"),
    ) { uri ->
        if (uri != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val der = GoogleCa.ca(context).cert.encoded
                    val stream = context.contentResolver.openOutputStream(uri)
                        ?: error("فایل قابل نوشتن نیست")
                    stream.use { it.write(der) }
                }
                toast(context, "گواهی ذخیره شد. برای نصب به تنظیمات امنیت گوشی بروید.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                io.aimobix.vpn.service.AppLog.warn(io.aimobix.vpn.model.LogCategory.APP,
                    "CA export failed: ${e.javaClass.simpleName}")
                toast(context, "ذخیره نشد: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                caRevision++
            }
        }
    }
    fun saveCertificate() {
        try {
            exportCa.launch("aimobix-relay-ca.crt")
        } catch (e: android.content.ActivityNotFoundException) {
            toast(context, "انتخابگر فایل پیدا نشد. از کپی متن گواهی استفاده کنید.")
        }
    }
    if (confirmRepair) AlertDialog(
        onDismissRequest = { confirmRepair = false },
        title = { Text("بازسازی گواهی محلی؟") },
        text = { Text("کلید خراب حذف می‌شود. گواهی قبلی را از تنظیمات گوشی حذف کنید و پس از گرفتن خروجی جدید، آن را دوباره نصب کنید.") },
        confirmButton = {
            TextButton(onClick = {
                confirmRepair = false
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { GoogleCa.resetDamaged(context) }
                        caRevision++
                        saveCertificate()
                    } catch (e: Exception) {
                        toast(context, "بازسازی انجام نشد. دسترسی فایل‌ها را بررسی کنید.")
                    }
                }
            }) { Text("بازسازی") }
        },
        dismissButton = { TextButton(onClick = { confirmRepair = false }) { Text("انصراف") } },
    )

    // The host settings sheet already provides vertical scroll; a nested
    // verticalScroll here crashes with infinity-max-height constraints.
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PanelCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("برنامه‌ها و وب با موزیلا", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                    color = AimobixColors.TextPrimary, modifier = Modifier.weight(1f))
                androidx.compose.material3.Switch(
                    checked = hybrid,
                    enabled = testingId.isEmpty() && !scanning,
                    onCheckedChange = {
                        GoogleScriptStore.setHybrid(context, it)
                        refresh()
                    },
                )
            }
            Text(if (hybrid)
                "HTTP روی پورت ۸۰ از اسکریپت شما می‌گذرد. HTTPS، سایر اتصال‌های TCP و UDP به موزیلا سپرده می‌شوند. IP نمایش‌داده‌شده مربوط به موزیلاست. به حساب موزیلا نیاز دارید و نصب گواهی لازم نیست."
            else
                "حالت وب فقط HTTP و HTTPS سازگار را پوشش می‌دهد. برای برنامه‌ها، حالت ترکیبی را روشن کنید. در هر دو حالت، برنامه‌های مستثنا از VPN خارج‌اند.",
                fontSize = 11.sp, color = AimobixColors.TextSecondary)
            Text("پس از تغییر حالت دوباره وصل شوید.", fontSize = 11.sp, color = AimobixColors.AmberGold)
        }

        // ── وضعیت کلی ───────────────────────────────────────────
        PanelCard {
            Text("گوگل اسکریپت — رلهٔ شخصی شما", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AimobixColors.TextPrimary)
            Spacer8()
            if (relays.isEmpty()) {
                Text(
                    "هنوز هیچ رله‌ای اضافه نشده. اول «مراحل راه‌اندازی» را ببینید تا اسکریپت را در حساب گوگل خودتان مستقر کنید، بعد شناسهٔ آن را اینجا بچسبانید.",
                    fontSize = 11.sp, color = AimobixColors.AmberGold,
                )
            } else {
                Text(
                    if (standard) "${relays.size} رله با HTTPS مستقیم" else "${relays.size} رله ذخیره شده است · ${GoogleScriptStore.activeIpPool(context).size} آی‌پی گوگل در چرخش · فرانت: $frontDomain",
                    fontSize = 11.sp, color = AimobixColors.TextSecondary,
                )
                if (!standard && (frontDraft != frontDomain || pinnedDraft != pinnedIp)) {
                    Text("قبل از تست رله، تغییرات دامنه و آی‌پی را ذخیره کنید.", color = AimobixColors.AmberGold, fontSize = 11.sp)
                }
                if (!standard && lastScan > 0) {
                    Text("آخرین اسکن: ${dateFmt.format(Date(lastScan))}", fontSize = 10.sp, color = AimobixColors.TextSecondary.copy(alpha = 0.7f))
                }
            }
        }

        // ── رله‌ها ───────────────────────────────────────────────
        PanelCard {
            Text("رله‌ها (/exec)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = AimobixColors.TextPrimary)
            Spacer4()
            Text(
                "هر رله = یک استقرار برنامهٔ وب در حساب گوگل خودتان. سهمیه به حساب گوگل وابسته است.",
                fontSize = 10.sp, color = AimobixColors.TextSecondary,
            )
            Spacer8()
            relays.forEach { relay ->
                val shortId = relay.deploymentId.takeLast(6)
                val report = relayTest[relay.id]
                val coolingUntil = relay.cooldownUntilMs
                val cooling = coolingUntil > System.currentTimeMillis()
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                        .background(Color.White.copy(alpha = 0.06f))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("…$shortId", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = AimobixColors.TextPrimary)
                        Text(
                            when {
                                cooling -> "در استراحت تا ${dateFmt.format(Date(coolingUntil))}"
                                relay.lastOkMs > 0 -> "✅ آخرین موفقیت: ${dateFmt.format(Date(relay.lastOkMs))}"
                                else -> "هنوز تست موفق نداشته"
                            },
                            fontSize = 9.5.sp, color = AimobixColors.TextSecondary.copy(alpha = 0.8f),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            enabled = testingId.isEmpty() && (standard || (frontDraft == frontDomain && pinnedDraft == pinnedIp)),
                            onClick = {
                                if (testingId.isEmpty()) {
                                    testingId = relay.id
                                    relayTest[relay.id] = "در حال تست…"
                                    scope.launch {
                                        val ip = GoogleScriptStore.relayIp(context)
                                        val sni = GoogleScriptStore.frontDomain(context)
                                        val result = withContext(Dispatchers.IO) {
                                            RelayClient.probe(context, relay, ip, sni)
                                        }
                                        relayTest[relay.id] = when (result) {
                                            is RelayResult.Success -> "✅ درست شد! گوگل با کد ${result.status} پاسخ داد"
                                            else -> "✗ ${result.detail}"
                                        }
                                        if (result is RelayResult.Success) GoogleScriptStore.markRelayOk(context, relay)
                                        testingId = ""
                                        refresh(changed = false)
                                    }
                                }
                            },
                        ) { Text(if (testingId == relay.id) "…" else "تست", fontSize = 11.sp) }
                        TextButton(onClick = { GoogleScriptStore.removeRelay(context, relay.id); refresh() }) {
                            Text("حذف", fontSize = 11.sp, color = Color(0xFFFF8A80))
                        }
                    }
                    TextButton(onClick = { copyRelayScript(context, relay.authKey) }) {
                        Text("کپی کد با رمز همین رله", fontSize = 11.sp)
                    }
                    Text("برای به‌روزرسانی، کد را در پروژهٔ خودتان ذخیره کنید و در Manage deployments گزینهٔ Edit و سپس New version و Deploy را بزنید.",
                        fontSize = 10.sp, color = AimobixColors.TextSecondary)
                    if (report != null) {
                        Spacer4()
                        Text(report, fontSize = 10.sp, color = AimobixColors.TextSecondary)
                    }
                }
                Spacer4()
            }
            Button(onClick = { addOpen = true }, modifier = Modifier.fillMaxWidth()) {
                Text("+ افزودن رله", fontSize = 12.sp)
            }
        }

        PanelCard {
            Text("اتصال مستقیم HTTPS به گوگل", color = AimobixColors.TextPrimary)
            androidx.compose.material3.Switch(
                checked = standard,
                enabled = !scanning && testingId.isEmpty(),
                onCheckedChange = {
                    GoogleScriptStore.setStandardHttps(context, it)
                    refresh()
                },
            )
            Text("در حالت مستقیم، برنامه از آدرس رسمی گوگل استفاده می‌کند و تنظیمات آی‌پی و دامنه اعمال نمی‌شوند.",
                fontSize = 11.sp, color = AimobixColors.TextSecondary)
        }
        if (!standard) {
            // ── آی‌پی‌های گوگل ────────────────────────────────────────
            PanelCard {
                Text("آی‌پی‌های گوگل (چرخش خودکار)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = AimobixColors.TextPrimary)
                Spacer4()
                Text(
                    "اسکنر روی همین اینترنتِ شما آی‌پی‌هایی را که واقعاً TLS گوگل جواب می‌دهند پیدا می‌کند و ترافیک رله از بینشان می‌چرخد.",
                    fontSize = 10.sp, color = AimobixColors.TextSecondary,
                )
                Spacer8()
                Button(
                    onClick = {
                        if (!scanning) {
                            scanning = true
                            scanFound = -1
                            scanProgress = "در حال دریافت فهرست آی‌پی‌های گوگل…"
                            scope.launch {
                                try {
                                    val front = GoogleScriptStore.frontDomain(context)
                                    val report = GoogleIpScanner.scan(context, front) { done, total, found ->
                                        scanProgress = "در حال بررسی $done از $total… (پیدا شد: $found)"
                                    }
                                    scanFound = report.working.size
                                    scanProgress = if (report.working.isEmpty()) {
                                        "هیچ آی‌پی پاسخ‌گویی نبود (منبع: ${report.source}). با اینترنت دیگری اسکن کنید یا فرانت‌دامین را عوض کنید."
                                    } else if (pinnedIp.isNotBlank()) {
                                        "فهرست به‌روز شد. تا زمان بازگشت به حالت خودکار، آی‌پی ثابت استفاده می‌شود."
                                    } else {
                                        "✅ ${report.working.size} آی‌پی سالم پیدا شد — سریع‌ترین: ${report.working.first().first} (${report.working.first().second} ms). از همین لحظه در چرخش است."
                                    }
                                    refresh(changed = report.working.isNotEmpty() && pinnedIp.isBlank())
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    scanProgress = "اسکن کامل نشد. اتصال را بررسی کنید."
                                } finally {
                                    scanning = false
                                }
                            }
                        }
                    },
                    enabled = !scanning && frontDraft == frontDomain,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (scanning) "اسکن در حال اجرا…" else "🔍 اسکن آی‌پی‌های گوگل روی اینترنت من", fontSize = 12.sp)
                }
                if (scanProgress.isNotBlank()) {
                    Spacer4()
                    Text(scanProgress, fontSize = 10.sp, color = AimobixColors.TextSecondary)
                }
                Spacer8()
                Text("آی‌پی ثابت (خالی = چرخش خودکار)", fontSize = 11.sp, color = AimobixColors.TextSecondary)
                Spacer4()
                InputField(value = pinnedDraft, onValueChange = { pinnedDraft = it }, hint = "مثلاً 216.239.38.120")
                Spacer4()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        if (GoogleScriptStore.setPinnedIp(context, pinnedDraft)) {
                            pinnedDraft = pinnedDraft.trim()
                            refresh(changed = pinnedDraft != pinnedIp)
                            toast(context, "ذخیره شد")
                        } else toast(context, "آدرس IP معتبر نیست")
                    }) { Text("ذخیره", fontSize = 11.sp) }
                    if (pinnedIp.isNotBlank()) TextButton(onClick = { pinnedDraft = ""; GoogleScriptStore.setPinnedIp(context, ""); refresh() }) { Text("بازگشت به خودکار", fontSize = 11.sp) }
                }
                Spacer8()
                Text("دامنهٔ گوگل (SNI) — قبل از اسکن ذخیره کنید", fontSize = 11.sp, color = AimobixColors.TextSecondary)
                Spacer4()
                InputField(value = frontDraft, onValueChange = { frontDraft = it }, hint = "www.google.com")
                Spacer4()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = !scanning, onClick = {
                        if (GoogleScriptStore.setFrontDomain(context, frontDraft)) {
                            frontDraft = GoogleScriptStore.frontDomain(context)
                            frontResult = "ذخیره شد"
                            refresh(changed = frontDraft != frontDomain)
                        } else frontResult = "دامنهٔ گوگل معتبر نیست"
                    }) { Text("ذخیره", fontSize = 11.sp) }
                    TextButton(onClick = {
                        scope.launch {
                            val domain = GoogleScriptStore.normalizeFrontDomain(frontDraft)
                            if (domain.isEmpty() || !GoogleScriptStore.validPin(pinnedDraft)) {
                                frontResult = "دامنه یا IP معتبر نیست"
                                return@launch
                            }
                            frontResult = "در حال تست…"
                            val ip = pinnedDraft.trim().ifEmpty { GoogleScriptStore.nextActiveIp(context) }
                            val ms = withContext(Dispatchers.IO) { GoogleIpScanner.probe(ip, domain) }
                            frontResult = if (ms != null) "✅ فرانت جواب داد (${ms} ms) روی $ip" else "✗ جواب نداد — آی‌پی یا فرانت را عوض کنید"
                        }
                    }) { Text("تست فرانت", fontSize = 11.sp) }
                }
                if (frontResult.isNotBlank()) Text(frontResult, fontSize = 10.sp, color = AimobixColors.TextSecondary)
            }
        }

        if (!hybrid) {
            // ── گواهی CA ─────────────────────────────────────────────
            PanelCard {
                Text("گواهی ریشه برای HTTPS سازگار", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = AimobixColors.TextPrimary)
                Spacer4()
                Text(
                    caHealth,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    color = when {
                        caHealth.startsWith("✅") -> AimobixColors.ConnectedGreen
                        caHealth.startsWith("⚠️") || caHealth.startsWith("فایل") -> Color(0xFFFFB74D)
                        else -> AimobixColors.TextSecondary
                    },
                )
                Spacer4()
                Text(
                    "برای HTTPS سازگار، Aimobix محتوای رمزگشایی‌شده را به اسکریپت شما می‌فرستد. نصب CA روی اعتماد برنامه‌های دیگر هم اثر می‌گذارد. اثر انگشت را مقایسه کنید و پس از پایان استفاده، گواهی را حذف کنید.",
                    fontSize = 10.sp, color = AimobixColors.TextSecondary,
                )
                Spacer8()
                Button(
                    onClick = { saveCertificate() },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("📤 خروجی گواهی (aimobix-relay-ca.crt)", fontSize = 12.sp) }
                Spacer4()
                if (caHealth.startsWith("فایل")) {
                    TextButton(onClick = { confirmRepair = true }) { Text("بازسازی گواهی خراب") }
                }
                TextButton(onClick = {
                    scope.launch {
                        try {
                            copyPem(context, withContext(Dispatchers.IO) { GoogleCa.caPem(context) })
                            toast(context, "متن گواهی کپی شد")
                        } catch (e: Exception) {
                            toast(context, "کپی گواهی انجام نشد")
                        } finally {
                            caRevision++
                        }
                    }
                }, modifier = Modifier.fillMaxWidth()) {
                    Text("📋 کپی متن گواهی (PEM) — اگر ذخیرهٔ فایل کار نکرد", fontSize = 11.sp)
                }
                TextButton(onClick = {
                    runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)) }
                        .onFailure { toast(context, "تنظیمات امنیت گوشی را باز کنید.") }
                }) { Text("باز کردن تنظیمات امنیت گوشی") }
                Spacer4()
                Text(
                    "نصب: تنظیمات گوشی ← امنیت ← «رمزنگاری و اعتبارنامه‌ها» ← «نصب یک گواهی» ← «گواهی CA» ← فایل را انتخاب کنید.",
                    fontSize = 9.5.sp, color = AimobixColors.TextSecondary.copy(alpha = 0.75f),
                )
            }
        }

        // ── راهنمای گام‌به‌گام ────────────────────────────────────
        Button(onClick = { wizardOpen = true }, modifier = Modifier.fillMaxWidth()) {
            Text("📖 راهنمای گام‌به‌گام — از صفر تا «متصل شدم»", fontSize = 12.5.sp)
        }

        // ── محدودیت‌های صادقانه ───────────────────────────────────
        PanelCard {
            Text("محدودیت‌ها — بدانید پیش از شروع", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = AimobixColors.TextPrimary)
            Spacer4()
            listOfNotNull(
                if (hybrid) null else "رله فقط HTTP روی پورت ۸۰ و HTTPS روی ۴۴۳ را برای سایت‌ها و برنامه‌های سازگار پوشش می‌دهد. در حالت وب، پورت‌های دیگر و UDP مسدود می‌شوند.",
                if (hybrid) null else "در HTTPS برنامه باید به گواهی کاربر اعتماد کند. محتوای درخواست در گوشی و اسکریپت قابل خواندن است. فقط از اسکریپت خودتان استفاده کنید.",
                "برای برنامه‌ها و تماس‌ها از حالت ترکیبی یا VPN کامل استفاده کنید.",
                "سهمیهٔ روزانهٔ گوگل به حساب وابسته است. ساخت چند استقرار با یک حساب سهمیه را بیشتر نمی‌کند.",
                "حساب گوگل شما: فقط کدِ شما و Fetch شما داخل گوگل اجراست؛ ما به حساب شما دسترسی نداریم.",
            ).forEach { line ->
                Text("• $line", fontSize = 9.5.sp, color = AimobixColors.TextSecondary)
                Spacer4()
            }
        }
    }

    // ── افزودن رله ─────────────────────────────────────────────
    if (addOpen) {
        var deploymentDraft by remember { mutableStateOf("") }
        val pendingKey = remember { GoogleScriptStore.pendingKey(context) }
        var keyDraft by remember { mutableStateOf(pendingKey) }
        var error by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { addOpen = false },
            title = { Text("افزودن رلهٔ گوگل اسکریپت", fontSize = 15.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("لینک استقرار یا شناسهٔ آن (AKfyc…/exec):", fontSize = 11.sp)
                    InputField(value = deploymentDraft, onValueChange = { deploymentDraft = it }, hint = "https://script.google.com/macros/s/AKfyc…/exec")
                    Text(if (pendingKey.isNotEmpty() && keyDraft == pendingKey)
                        "رمز کد کپی‌شده وارد شده است. برای استقرار دیگری، رمز آن را جایگزین کنید."
                    else "رمز AUTH_KEY در Code.gs", fontSize = 11.sp)
                    InputField(secret = true, value = keyDraft, onValueChange = { keyDraft = it }, hint = "رمز را اینجا بچسبانید")
                    if (error.isNotBlank()) Text(error, fontSize = 10.sp, color = Color(0xFFFF8A80))
                    TextButton(onClick = {
                        pasteFromClipboard(context)?.let { deploymentDraft = it }
                    }) { Text("📋 چسباندن لینک از کلیپ‌بورد", fontSize = 11.sp) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        GoogleScriptStore.addRelay(context, deploymentDraft, keyDraft)
                        addOpen = false
                        refresh()
                    } catch (e: IllegalArgumentException) {
                        error = e.message ?: "ورودی نامعتبر است"
                    }
                }) { Text("افزودن", fontSize = 13.sp) }
            },
            dismissButton = {
                TextButton(onClick = { addOpen = false }) { Text("انصراف", fontSize = 13.sp) }
            },
        )
    }

    // ── راهنمای گام‌به‌گام (تمام‌صفحه) ──────────────────────────
    if (wizardOpen) {
        GoogleScriptWizard(
            hybrid = hybrid,
            onDismiss = { wizardOpen = false },
            onCopyCode = { copyRelayScript(context, GoogleScriptStore.setupKey(context)) },
            onOpenScriptSite = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://script.google.com")))
                }
            },
            onShareCa = { saveCertificate() },
        )
    }
}

@Composable
private fun PanelCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
            .background(Color.White.copy(alpha = 0.055f))
            .border(0.7.dp, Color.White.copy(alpha = 0.10f), androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) { content() }
}

@Composable
private fun Spacer4() = androidx.compose.foundation.layout.Spacer(Modifier.height(4.dp))

@Composable
private fun Spacer8() = androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))

@Composable
private fun InputField(value: String, onValueChange: (String) -> Unit, hint: String, secret: Boolean = false) {
    androidx.compose.foundation.layout.Box(
        modifier = Modifier.fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.07f))
            .border(0.7.dp, Color.White.copy(alpha = 0.14f), androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        if (value.isEmpty()) {
            Text(hint, fontSize = 11.sp, color = AimobixColors.TextSecondary.copy(alpha = 0.65f))
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            singleLine = true,
            textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 12.sp),
            cursorBrush = SolidColor(AimobixColors.AmberGold),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun pasteFromClipboard(context: Context): String? {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    return cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
}

private fun copyRelayScript(context: Context, key: String) {
    runCatching {
        val template = context.assets.open("googlescript_relay.gs").bufferedReader().use { it.readText() }
        val clip = ClipData.newPlainText("Aimobix Code.gs", RelayScript.render(template, key))
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(clip)
    }.onSuccess {
        toast(context, "کد با رمز اختصاصی کپی شد. فقط در پروژهٔ شخصی خودتان بچسبانید.")
    }.onFailure {
        toast(context, "کپی کد انجام نشد. دوباره تلاش کنید.")
    }
}

private fun toast(context: Context, text: String) =
    android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()

private fun copyPem(context: Context, pem: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: error("clipboard unavailable")
    cm.setPrimaryClip(ClipData.newPlainText("Aimobix Relay CA", pem))
}

/** گام‌به‌گام از صفر تا اتصال — همان ترتیبی که کاربر در گوشی طی می‌کند. */
@Composable
private fun GoogleScriptWizard(
    hybrid: Boolean,
    onDismiss: () -> Unit,
    onCopyCode: () -> Unit,
    onOpenScriptSite: () -> Unit,
    onShareCa: () -> Unit,
) {
    data class Step(val title: String, val body: String)
    val steps = remember(hybrid) {
        listOf(
            Step("قدم ۱ — چرا این روش؟", "این روش فقط درخواست‌های HTTP و HTTPS سازگار را به اسکریپت حساب شما می‌فرستد. محتوای این درخواست‌ها در اسکریپت قابل خواندن است."),
            Step("قدم ۲ — وارد script.google.com شوید", "با حساب گوگل خودتان وارد https://script.google.com شوید. اگر در حال حاضر فیلتر است، یک‌بار با اینترنتِ آزاد (یا یک VPN موقت فقط برای همین صفحه) باز کنید؛ بعد از نصب دیگر لازم نیست — برنامه فقط شناسهٔ استقرار را می‌خواند."),
            Step("قدم ۳ — پروژهٔ جدید", "«پروژه جدید» (New project) را بزنید. یک فایل Code.gs با نمونهٔ myFunction باز می‌شود. تمام محتوای آن را پاک کنید."),
            Step("قدم ۴ — جایگزینی کل فایل", "«کپی کد اسکریپت» را بزنید. در ویرایشگر گوگل همهٔ متن Code.gs را انتخاب و پاک کنید. کد را یک بار بچسبانید. اولین خط با var AUTH_KEY شروع می‌شود. بعد از آخرین } نباید متن یا علامتی باقی بماند."),
            Step("قدم ۵ — رمز خودکار", "رمز اختصاصی در کد قرار گرفته و در فرم افزودن رله آماده است. کد را به اشتراک نگذارید. برای اصلاح رلهٔ قبلی از «کپی کد با رمز همین رله» در ردیف آن استفاده کنید."),
            Step("قدم ۶ — ذخیره و «استقرار»", "Ctrl/Cmd+S را بزنید. بعد بالا سمت راست: «استقرار» (Deploy) ← «استقرار جدید» (New deployment)."),
            Step("قدم ۷ — نوع استقرار", "کنار «انتخاب نوع» (Select type) روی چرخ‌دنده ⚙ بزنید و «برنامهٔ وب» (Web app) را انتخاب کنید.\n\nتنظیمات:\n• Execute as → «من» (Me)\n• Who has access → «هر کسی» (Anyone)\n\nبعد «استقرار» (Deploy) را بزنید."),
            Step("قدم ۸ — اجازهٔ دسترسی", "کد و مجوزهای درخواستی را بررسی کنید. فقط به پروژهٔ خودتان و در صورت اعتماد مجوز بدهید."),
            Step("قدم ۹ — شناسهٔ استقرار را بردارید", "بعد از استقرار، گوگل یک آدرس می‌دهد:\nhttps://script.google.com/macros/s/AKfyc…/exec\n\nشناسهٔ AKfyc… را کپی کنید: در برنامه ← تنظیمات متد «گوگل اسکریپت» ← «+ افزودن رله» ← لینک یا شناسه را بچسبانید و رمز خودکار را نگه دارید ← «افزودن» ← بعد ردیف ← دکمهٔ «تست». باید بنویسد ✅ درست شد."),
            if (hybrid) Step("قدم ۱۰ — حساب موزیلا", "در متد موزیلا وارد حساب شوید. حالت ترکیبی نیازی به نصب گواهی ندارد.") else Step("قدم ۱۰ — فقط در حالت وب، برای HTTPS سازگار", "در برنامه دکمهٔ «📤 خروجی گواهی» را بزنید؛ محل ذخیرهٔ فایل aimobix-relay-ca.crt را انتخاب کنید. بعد:\n\n۱) تنظیمات گوشی ← «امنیت و حریم خصوصی»\n۲) «رمزنگاری و اعتبارنامه‌ها» ← «نصب یک گواهی»\n۳) «گواهی CA» ← فایل را انتخاب کنید ← تأیید\n\nدر حالت ترکیبی از این مرحله عبور کنید."),
            Step("قدم ۱۱ — اتصال", "رله را تست کنید. در حالت وب، وضعیت گواهی را نیز بررسی کنید. سپس در صفحهٔ اصلی روی اتصال بزنید. موفقیت تست رله به معنی پذیرش گواهی در همهٔ برنامه‌ها نیست."),
            Step("قدم ۱۲ — نکته‌های حرفه‌ای", "سهمیه به حساب گوگل وابسته است. چند استقرار در یک حساب سهمیه را افزایش نمی‌دهد. برای برنامه‌ها و UDP حالت ترکیبی را انتخاب کنید."),
        )
    }
    var index by remember { mutableStateOf(0) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .background(Color(0xFF12141F))
                .padding(horizontal = 18.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("راه‌اندازی گوگل اسکریپت", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = AimobixColors.TextPrimary, modifier = Modifier.weight(1f))
                Text("${index + 1} / ${steps.size}", fontSize = 12.sp, color = AimobixColors.TextSecondary)
                TextButton(onClick = onDismiss) { Text("بستن ✕", fontSize = 13.sp) }
            }
            Spacer4()
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                steps.indices.forEach { i ->
                    Column(
                        modifier = Modifier.weight(1f).height(3.dp)
                            .clip(androidx.compose.foundation.shape.RoundedCornerShape(2.dp))
                            .background(if (i <= index) AimobixColors.AmberGold else Color.White.copy(alpha = 0.12f)),
                    ) {}
                }
            }
            Spacer8()
            val step = steps[index]
            Text(step.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = AimobixColors.AmberGold)
            Spacer4()
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 2.dp),
            ) {
                Text(step.body, fontSize = 12.sp, color = AimobixColors.TextPrimary, lineHeight = 19.sp)
                Spacer8()
                if (index == 3) {
                    Button(onClick = onCopyCode, modifier = Modifier.fillMaxWidth()) { Text("📋 کپی کد اسکریپت با رمز خودکار", fontSize = 12.sp) }
                    Spacer4()
                    TextButton(onClick = onOpenScriptSite, modifier = Modifier.fillMaxWidth()) { Text("باز کردن script.google.com ←", fontSize = 12.sp) }
                }
                if (index == 9 && !hybrid) {
                    Button(onClick = onShareCa, modifier = Modifier.fillMaxWidth()) { Text("📤 خروجی گواهی CA", fontSize = 12.sp) }
                }
            }
            Spacer8()
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(onClick = { if (index > 0) index-- }, enabled = index > 0) { Text("→ قبلی", fontSize = 13.sp) }
                androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                if (index < steps.lastIndex) {
                    Button(onClick = { index++ }) { Text("بعدی ←", fontSize = 13.sp) }
                } else {
                    Button(onClick = onDismiss) { Text("آماده‌ام — بریم سراغ اتصال ✅", fontSize = 12.sp) }
                }
            }
        }
    }
}
