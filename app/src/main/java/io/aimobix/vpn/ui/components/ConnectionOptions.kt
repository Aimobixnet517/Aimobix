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
fun ChainButton(available: Boolean, connect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("chain",0) }
    val ink = AimobixColors.TextPrimary
    val accent = AimobixColors.AmberGold
    Column(Modifier.background(ink.copy(alpha=.07f),RoundedCornerShape(15.dp))
        .clickable { open = true }.padding(horizontal=6.dp,vertical=5.dp),
        horizontalAlignment=Alignment.CenterHorizontally) {
        Text("🔗 زنجیره اتصال", color=ink, fontSize=12.sp, maxLines=1)
        Text("انتخاب مسیر پشتیبان", color=accent,fontSize=10.sp,maxLines=1)
    }
    if (!open) return
    val methods = MethodRegistry.methods.filter { it.isAvailable }
    var primary by remember { mutableStateOf(prefs.getString("primary","googlescript")!!) }
    var backup by remember { mutableStateOf(prefs.getString("backup","mozilla")!!) }
    var tab by remember { mutableStateOf(0) }
    var hybrid by remember { mutableStateOf(GoogleScriptStore.hybrid(ctx)) }
    var hop by remember { mutableStateOf(prefs.getBoolean("torHop",false)) }
    fun save() {
        prefs.edit().putString("primary",primary).putString("backup",backup)
            .putBoolean("torHop",hop).apply()
        GoogleScriptStore.setHybrid(ctx,hybrid)
        open = false
    }
    AlertDialog(onDismissRequest={ open=false }, title={ Text("زنجیره اتصال") }, text={
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Row {
                listOf("روش اول","پشتیبان","ترکیبی").forEachIndexed { index, label ->
                    TextButton(onClick={tab=index}) { Text(if (tab==index) "● $label" else label) }
                }
            }
            if (tab == 2) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Switch(hybrid,{hybrid=it})
                    Text(" گوگل اسکریپت + موزیلا")
                }
                Text("تقسیم ترافیک در روش گوگل اسکریپت. HTTP پورت ۸۰ از اسکریپت و بقیه از حساب موزیلا می‌گذرد.",fontSize=13.sp)
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Switch(hop,{hop=it})
                    Text(" تور سپس سایفون")
                }
                Text("با انتخاب سایفون، ابتدا تور وصل می‌شود و سایفون از آن عبور می‌کند. فقط خودکار، مستقیم، CDN و آی‌پی تمیز پشتیبانی می‌شوند.",fontSize=13.sp)
            } else {
                Text("اول " + MethodRegistry.descriptorFor(primary).nameFa + "، پشتیبان " +
                    (if (backup.isBlank()) "خاموش" else MethodRegistry.descriptorFor(backup).nameFa))
                Text("اگر روش اول متصل نشود یا تونل از کار بیفتد، برنامه یک بار به پشتیبان می‌رود. هنگام تغییر، اتصال ممکن است مستقیم شود.",fontSize=12.sp)
                if (tab==1) TextButton(onClick={ backup="" }) { Text("بدون پشتیبان") }
                methods.filter { tab==0 || it.id!=primary }.forEach { method ->
                    val selected = (if (tab==0) primary else backup) == method.id
                    Row(Modifier.fillMaxWidth().clickable {
                        if (tab==0) {
                            if (backup==method.id) backup=primary
                            primary=method.id
                        } else backup=method.id
                    }, verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(selected,null,Modifier.padding(10.dp))
                        Text(method.nameFa,Modifier.weight(1f))
                        if (selected && tab==0) Button(onClick={save(); connect(primary)},enabled=available) { Text("اتصال") }
                    }
                }
            }
            if (!available) Text("برای تغییر مسیر ابتدا قطع کنید.")
        }
    },confirmButton={TextButton(onClick={save()},enabled=available){Text("ذخیره")}},
       dismissButton={TextButton(onClick={open=false}){Text("انصراف")}})
}

@Composable
fun PsiphonPanel(onReconnect: () -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("psiphon",0)
    var mode by remember { mutableStateOf(prefs.getString("mode","auto")) }
    Text("سایفون • روش اتصال",color=AimobixColors.TextPrimary)
    listOf("auto" to "خودکار • اول آخرین روش موفق", "direct" to "مستقیم • انتخاب پروتکل", "cdn" to "دامین فرانتینگ (CDN)",
        "ip" to "آی‌پی تمیز", "community" to "رلهٔ کاربران", "personal" to "کاندوئیت شخصی",
        "proxy" to "پراکسی سرور").forEach { (key,title) ->
        Row(Modifier.fillMaxWidth().clickable {
            mode=key
            prefs.edit().putString("mode",key).apply()
        },verticalAlignment=Alignment.CenterVertically) {
            RadioButton(mode==key,null,Modifier.padding(10.dp))
            Text(title,color=AimobixColors.TextPrimary)
        }
    }
    @Composable fun field(key: String,label: String,secret: Boolean=false) = androidx.compose.runtime.key(key) {
        var text by remember { mutableStateOf(SecureVault.decrypt(prefs.getString(key,"").orEmpty())) }
        OutlinedTextField(text,{
            text=it
            prefs.edit().putString(key,if (secret) SecureVault.encrypt(it) else it).apply()
        },label={ Text(label) }, singleLine=true,modifier=Modifier.fillMaxWidth(),
            visualTransformation=if(secret) PasswordVisualTransformation() else VisualTransformation.None)
    }
    when(mode) {
        "ip" -> {
            field("ip","IPv4 / IPv6")
            var provider by remember { mutableStateOf(prefs.getString("provider", "").orEmpty()) }
            Row {
                listOf("BACEC04E64813F2B" to "Akamai", "089D05B86ACE8D3B" to "Fastly").forEach { (id, name) ->
                    TextButton(onClick = {
                        provider = id
                        prefs.edit().putString("provider", id).apply()
                    }) { Text(if (id == provider) "✓ $name" else name) }
                }
            }
        }
        "direct" -> {
            var protocol by remember { mutableStateOf(prefs.getString("protocol", "").orEmpty()) }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                listOf("", "TLS-OSSH", "QUIC-OSSH", "OSSH", "SSH", "SHADOWSOCKS-OSSH",
                    "UNFRONTED-MEEK-HTTPS-OSSH", "UNFRONTED-MEEK-OSSH").forEach { name ->
                    TextButton(onClick = {
                        protocol = name
                        prefs.edit().putString("protocol", name).apply()
                    }) { Text((if (protocol == name) "✓ " else "") + name.ifEmpty { "همه" }) }
                }
            }
        }
        "personal" -> field("pair","لینک یا شناسهٔ جفت‌سازی",true)
        "proxy" -> {
            Text("https://host:443  •  socks5://host:1080  •  http://host:8080",color=AimobixColors.TextSecondary)
            field("proxy","نشانی کامل پراکسی",true)
        }
    }
    var region by remember { mutableStateOf(prefs.getString("region","").orEmpty().uppercase()) }
    var expanded by remember { mutableStateOf(false) }
    val countries = prefs.getStringSet("regions", null)?.sorted()
        ?: "AT AU BE CA CH CZ DE DK ES FI FR GB ID IE IN IT JP LT NL NO PL RO RS SE SG US".split(" ")
    fun label(code: String) = if (code.isEmpty()) "خودکار" else
        "$code · ${java.util.Locale("", code).getDisplayCountry(java.util.Locale("fa"))}"
    Box {
        OutlinedButton(onClick = { expanded = true }) { Text("کشور خروجی · ${label(region)}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
            modifier = Modifier.heightIn(max = 340.dp)) {
            (listOf("") + countries).forEach { code ->
                DropdownMenuItem(text = { Text(label(code)) }, onClick = {
                    region = code
                    prefs.edit().putString("region", code).apply()
                    expanded = false
                })
            }
        }
    }
    val state by io.aimobix.vpn.service.VpnStateBus.state.collectAsState()
    if (state.activeMethodId == "psiphon" && state.phase == io.aimobix.vpn.model.ConnectionPhase.CONNECTED) {
        Button(onClick = onReconnect) { Text("اعمال و اتصال مجدد") }
    }
    Text("تغییرات در اتصال بعدی اعمال می‌شود. فقط ترافیک TCP و درخواست‌های DNS پشتیبانی می‌شوند.",color=AimobixColors.TextSecondary)
}

@Composable
fun UpdatePanel() {
    val app = LocalContext.current.applicationContext as io.aimobix.vpn.AimobixApp
    val settings by app.preferencesStore.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf(app.getSharedPreferences("updates",0).getString("report","").orEmpty()) }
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
            Text("فهرست سرورها و نسخه‌ها بررسی می‌شوند. سایفون فهرست امضاشده را هنگام اتصال می‌گیرد. برای ارتقای موتور، نسخهٔ امضاشدهٔ برنامه را نصب کنید.")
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
