package io.aimobix.vpn.ui.components
import kotlinx.coroutines.launch
import io.aimobix.vpn.security.SecureVault

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.googlescript.GoogleScriptStore
import io.aimobix.vpn.ui.theme.AimobixColors

@Composable
fun UpdatePanel() {
    val app = LocalContext.current.applicationContext as io.aimobix.vpn.AimobixApp
    val settings by app.preferencesStore.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf(app.getSharedPreferences("updates",0).getString("reportV2","").orEmpty()) }
    TextButton(onClick={open=true}) { Text("↻  بروزرسانی داخلی",color=AimobixColors.AmberGold) }
    if (open) AlertDialog(onDismissRequest={open=false},title={Text("بروزرسانی داخلی")},text={
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("بررسی روزانه",Modifier.weight(1f))
                Switch(settings.dailyEngineSync,{ enabled ->
                    app.preferencesStore.setDailyEngineSync(enabled)
                    if(enabled) io.aimobix.vpn.worker.EngineUpdateWorker.schedule(app)
                    else io.aimobix.vpn.worker.EngineUpdateWorker.cancel(app)
                })
            }
            Text("فهرست سرورها و نسخه‌ها بررسی می‌شوند. برای ارتقای موتور، نسخهٔ امضاشدهٔ برنامه را نصب کنید.")
            Text(report)
            val handler = androidx.compose.ui.platform.LocalUriHandler.current
            TextButton(onClick={handler.openUri(io.aimobix.vpn.BuildConfig.RELEASES_URL)}) { Text("نسخه‌های گیت‌هاب") }
        }
    },confirmButton={TextButton(enabled=!running,onClick={
        running=true
        scope.launch {
            try { report=io.aimobix.vpn.worker.InternalUpdate.run(app) }
            finally { running=false }
        }
    }) {Text(if(running) "در حال بررسی…" else "اکنون بررسی کن")}},
        dismissButton={TextButton(onClick={open=false}){Text("بستن")}})
}
