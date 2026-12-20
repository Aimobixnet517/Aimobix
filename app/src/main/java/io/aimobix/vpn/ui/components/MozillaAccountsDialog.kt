package io.aimobix.vpn.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.mozilla.MozillaEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun MozillaAccountsDialog(
    visible: Boolean,
    language: AppLanguage,
    onAdd: () -> Unit,
    onChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    val context = LocalContext.current
    val engine = remember { MethodRegistry.engineFor(MozillaEngine.ID) as? MozillaEngine }
    val scope = rememberCoroutineScope()
    val isFa = language == AppLanguage.FA
    var accounts by remember { mutableStateOf<List<MozillaEngine.AccountRow>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }

    LaunchedEffect(refresh) {
        while (true) {
            val result = engine?.listAccounts(context)
            if (result != null && result.isSuccess) {
                accounts = result.getOrNull()
                failed = false
            } else {
                failed = true
            }
            delay(15_000)
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF141826)).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(if (isFa) "حساب‌های موزیلا" else "Mozilla accounts", color = Color.White, fontSize = 18.sp)
            Text(
                if (failed) {
                    if (isFa) "دریافت حساب‌ها ممکن نشد؛ دوباره تلاش کنید" else "Could not load accounts; try again"
                } else if (accounts == null) {
                    if (isFa) "در حال دریافت حساب‌ها…" else "Loading accounts…"
                } else {
                    if (isFa) "تعداد حساب‌ها: ${accounts?.size}" else "Accounts: ${accounts?.size}"
                }, color = Color.LightGray, fontSize = 13.sp,
            )
            Text(
                if (isFa) "هسته حساب‌ها را به ترتیب بررسی می‌کند و با رسیدن حجم به آستانهٔ تنظیم‌شده، حساب آمادهٔ بعدی را انتخاب می‌کند."
                else "The core checks accounts in order and selects the next ready account when the configured quota threshold is reached.",
                color = Color.LightGray, fontSize = 11.sp,
            )
            Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                accounts.orEmpty().forEachIndexed { index, account ->
                    val state = when {
                        !account.enabled -> if (isFa) "غیرفعال" else "Disabled"
                        account.active -> if (isFa) "فعال" else "Active"
                        account.status == "ready" -> if (isFa) "آماده" else "Ready"
                        account.status == "reserved" -> if (isFa) "سهمیه تمام شده یا نزدیک آستانه" else "Quota exhausted or at threshold"
                        account.status == "reauth_required" -> if (isFa) "نیاز به ورود دوباره" else "Sign in again"
                        else -> if (isFa) "در دسترس نیست" else "Unavailable"
                    }
                    val quota = when {
                        !account.usageKnown -> if (isFa) "حجم نامشخص" else "Quota unknown"
                        account.unlimited -> if (isFa) "حجم نامحدود" else "Unlimited quota"
                        else -> if (isFa) "مصرف: ${account.usedPercent.toInt().coerceIn(0, 100)}٪" else "Used: ${account.usedPercent.toInt().coerceIn(0, 100)}%"
                    }
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color.White.copy(alpha = .07f)).padding(10.dp)) {
                        Text("${index + 1}. ${account.email.ifBlank { if (isFa) "حساب" else "Account" }}", color = Color.White, fontSize = 13.sp)
                        Text("$state • $quota", color = Color.LightGray, fontSize = 11.sp)
                        if (account.enabled && !account.active && account.status == "ready") {
                            Text(if (isFa) "انتخاب این حساب" else "Activate account", color = Color(0xFF83D4B2), fontSize = 12.sp,
                                modifier = Modifier.clickable(enabled = !busy) {
                                    busy = true
                                    scope.launch {
                                        val result = engine?.activateAccount(context, account.id)
                                        failed = result == null || result.isFailure
                                        busy = false
                                        if (!failed) { refresh++; onChanged() }
                                    }
                                }.padding(top = 6.dp))
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Text(if (isFa) "افزودن حساب" else "Add account", color = Color(0xFF83D4B2), modifier = Modifier.clickable(onClick = onAdd).padding(6.dp))
                Text(if (isFa) "بستن" else "Close", color = Color.LightGray, modifier = Modifier.clickable(onClick = onDismiss).padding(6.dp))
            }
        }
    }
}
