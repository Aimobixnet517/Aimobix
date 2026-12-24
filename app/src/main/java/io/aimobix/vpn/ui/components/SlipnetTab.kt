package io.aimobix.vpn.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.slipnet.SlipnetEngine
import io.aimobix.vpn.engine.slipnet.SlipnetSources
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.ServerProbeStatus
import io.aimobix.vpn.service.AimobixVpnService
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * **تب اسلیپ‌نت / the SlipNet tab** — a dedicated full-screen, in-app tab for the
 * SlipNet method instead of mixing its UI into the shared Lantern/Proton sheet.
 *
 * Two real tabs:
 *  1. «کانفیگ‌ها» — searchable, filterable (همه/ساده/ENC) config list with per-row
 *     select + real liveness test (NS-delegation for DNS tunnels, TCP for direct
 *     types, CLI handshake for ENC when the key is set), auto-test, and manual
 *     refresh with an inline result message.
 *  2. «تنظیمات»   — the full upstream-parity settings panel ([SlipnetSettingsPanel]).
 *
 * Layout notes (crash hygiene): the config list is the only LazyColumn and lives in
 * a weighted, bounded position — never under a `verticalScroll` Column. The settings
 * tab uses plain Columns inside one `verticalScroll`.
 */
@Composable
fun SlipnetTab(
    configs: List<ServerConfigItem>,
    selectedTag: String,
    isTesting: Boolean,
    testingTags: Set<String>,
    language: AppLanguage,
    slipnetAutoRunning: Boolean,
    onSlipnetAuto: () -> Unit,
    onSelectConfig: (String) -> Unit,
    onTestAll: () -> Unit,
    onTestSingle: (String) -> Unit,
    onSlipnetSettingsChanged: () -> Unit,
    onOpenDnsScanner: () -> Unit,
    onDeleteFailed: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val isFa = language == AppLanguage.FA
    BackHandler { onDismiss() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val testLog by VpnStateBus.testLog.collectAsState()
    var tab by remember { mutableStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var encFilter by remember { mutableStateOf("all") } // all | plain | enc
    var syncing by remember { mutableStateOf(false) }
    var syncMessage by remember { mutableStateOf("") }
    var telegramUpdateDialogOpen by remember { mutableStateOf(false) }
    var deleteFailedDialogOpen by remember { mutableStateOf(false) }

    fun refreshNow() {
        if (syncing) return
        syncing = true
        syncMessage = if (isFa) "در حال بروزرسانی منابع…" else "Refreshing sources…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { SlipnetSources.syncAll(context) }.getOrNull()
            }
            // Republish from the updated cache — no network needed for this step.
            runCatching {
                MethodRegistry.engineFor(SlipnetEngine.ID).refreshServerConfigs(fetchRemote = false)
            }
            syncing = false
            syncMessage = when {
                result == null ->
                    if (isFa) "بروزرسانی ناموفق بود؛ کانفیگ‌های ذخیره‌شده حفظ شدند"
                    else "Refresh failed — saved configs were kept"
                else -> {
                    val base = if (isFa) "+${result.added} جدید • مجموع ${result.total}"
                        else "+${result.added} new • ${result.total} total"
                    if (result.failedSources > 0) base + if (isFa) " • ${result.failedSources} منبع در دسترس نبود" else " • ${result.failedSources} source(s) unreachable" else base
                }
            }
            AppLog.info(LogCategory.SLIPNET, "SlipNet tab refresh: $syncMessage")
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0E18))
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {

            // ── Header: logo + title + close ───────────────────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SlipnetGlassBadge(size = 38.dp)
                    Column {
                        Text(
                            text = if (isFa) "اسلیپ‌نت" else "SlipNet",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = AimobixColors.TextPrimary,
                        )
                        Text(
                            text = if (isFa) "تب اختصاصی • کانفیگ‌های رسمی و تلگرام" else "Dedicated tab • official & Telegram configs",
                            fontSize = 9.5.sp,
                            color = AimobixColors.TextSecondary,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.10f))
                        .border(0.8.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ui_close),
                        contentDescription = if (isFa) "بستن" else "Close",
                        tint = AimobixColors.TextPrimary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            // ── Tab strip ──────────────────────────────────────────────────
            val tabs = listOf(
                if (isFa) "کانفیگ‌ها (${configs.size})" else "Configs (${configs.size})",
                if (isFa) "تنظیمات" else "Settings",
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.White.copy(alpha = 0.05f))
                    .border(0.7.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(14.dp))
                    .padding(4.dp),
            ) {
                tabs.forEachIndexed { index, label ->
                    val selected = tab == index
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(11.dp))
                            .background(if (selected) AimobixColors.AmberGold else Color.Transparent)
                            .clickable { tab = index }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            color = if (selected) Color.Black else AimobixColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))

            when (tab) {
                0 -> {
                    // ── Configs tab ─────────────────────────────────────────
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White.copy(alpha = 0.06f))
                                .border(0.7.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                        ) {
                            if (searchQuery.isEmpty()) {
                                Text(
                                    text = if (isFa) "جستجو در کانفیگ‌ها…" else "Search configs…",
                                    fontSize = 11.5.sp,
                                    color = AimobixColors.TextSecondary.copy(alpha = 0.72f),
                                )
                            }
                            androidx.compose.foundation.text.BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                singleLine = true,
                                textStyle = androidx.compose.ui.text.TextStyle(
                                    color = AimobixColors.TextPrimary,
                                    fontSize = 12.sp,
                                ),
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(AimobixColors.AmberGold),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        // Telegram update — VPN-first, per user request: the configs
                        // live in t.me channels; the dialog tells the user to switch a
                        // VPN on (in-app or external) before we fetch them.
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF1D4ED8).copy(alpha = if (syncing) 0.6f else 1f))
                                .clickable(enabled = !syncing) { telegramUpdateDialogOpen = true }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (syncing) {
                                CircularProgressIndicator(
                                    color = Color.White,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(15.dp),
                                )
                            } else {
                                Text(text = "✈", fontSize = 13.sp, color = Color.White)
                            }
                            Text(
                                text = if (isFa) "به‌روزرسانی تلگرام" else "Telegram update",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                            )
                        }
                    }
                    if (syncMessage.isNotBlank()) {
                        Text(
                            text = syncMessage,
                            fontSize = 10.sp,
                            color = AimobixColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }

                    // Filter chips: all / plain / enc
                    val encCount = configs.count { it.protocolBadge.contains("ENC", ignoreCase = true) }
                    val plainCount = configs.size - encCount
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "all" to if (isFa) "همه (${configs.size})" else "All (${configs.size})",
                            "plain" to if (isFa) "ساده ($plainCount)" else "Plain ($plainCount)",
                            "enc" to if (isFa) "رمزنگاری ENC ($encCount)" else "ENC ($encCount)",
                        ).forEach { (key, label) ->
                            val sel = encFilter == key
                            Text(
                                text = label,
                                fontSize = 10.sp,
                                fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                                color = if (sel) Color.Black else AimobixColors.TextSecondary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(if (sel) AimobixColors.AmberGold else Color.White.copy(alpha = 0.08f))
                                    .border(0.7.dp, AimobixColors.AmberGold.copy(alpha = if (sel) 0.9f else 0.3f), RoundedCornerShape(percent = 50))
                                    .clickable { encFilter = key }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                        Spacer(modifier = Modifier.weight(1f))
                        // Negative-cleanup: ask before deleting (user consent required).
                        val failedCount = configs.count { it.consecutiveFailures > 0 }
                        if (failedCount > 0) {
                            Text(
                                text = if (isFa) "🗑 منفی‌ها ($failedCount)" else "🗑 Failed ($failedCount)",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFFF8A8A),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(Color(0xFFFF5C5C).copy(alpha = 0.12f))
                                    .border(0.8.dp, Color(0xFFFF5C5C).copy(alpha = 0.45f), RoundedCornerShape(percent = 50))
                                    .clickable { deleteFailedDialogOpen = true }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                        // Test-all button
                        Text(
                            text = if (isTesting) (if (isFa) "در حال تست…" else "testing…") else (if (isFa) "⚡ تست همه" else "⚡ Test all"),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = AimobixColors.ConnectedGreen,
                            modifier = Modifier
                                .clip(RoundedCornerShape(percent = 50))
                                .background(AimobixColors.ConnectedGreen.copy(alpha = if (isTesting) 0.08f else 0.18f))
                                .border(0.8.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.5f), RoundedCornerShape(percent = 50))
                                .clickable(enabled = !isTesting && configs.isNotEmpty()) { onTestAll() }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }

                    // Auto pick
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 2.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (slipnetAutoRunning) AimobixColors.AmberGold.copy(alpha = 0.16f) else Color(0xFF0E7490).copy(alpha = 0.35f))
                            .border(0.9.dp, if (slipnetAutoRunning) AimobixColors.AmberGold.copy(alpha = 0.65f) else Color(0xFF22D3EE).copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                            .clickable(enabled = !slipnetAutoRunning) { onSlipnetAuto() }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Text(text = if (slipnetAutoRunning) "⏳" else "⚡", fontSize = 14.sp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (slipnetAutoRunning) (if (isFa) "در حال تست خودکار…" else "Auto-testing…") else (if (isFa) "تست و انتخاب خودکار" else "Auto test & pick"),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = AimobixColors.TextPrimary,
                            )
                            Text(
                                text = if (isFa) "همه را امتحان و بهترین/سریع‌ترین را انتخاب می‌کند" else "Tries them all and picks the fastest that connects",
                                fontSize = 9.sp,
                                color = AimobixColors.TextSecondary,
                            )
                        }
                    }

                    SlipnetLiveTestStrip(entries = testLog, isFa = isFa)


                    val query = searchQuery.trim().lowercase()
                    val visible = configs
                        .filter { item ->
                            val badge = item.protocolBadge.uppercase()
                            when (encFilter) {
                                "enc" -> badge.contains("ENC")
                                "plain" -> !badge.contains("ENC")
                                else -> true
                            }
                        }
                        .filter { item ->
                            query.isEmpty() ||
                                item.serverName.lowercase().contains(query) ||
                                item.serverHost.lowercase().contains(query) ||
                                item.protocolBadge.lowercase().contains(query) ||
                                item.tag.lowercase().contains(query)
                        }
                        .sortedWith(
                            compareByDescending<ServerConfigItem> { it.delayMs > 0 }
                                .thenBy { if (it.delayMs > 0) it.delayMs else Int.MAX_VALUE },
                        )

                    Spacer(modifier = Modifier.height(6.dp))
                    if (visible.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(text = "∅", fontSize = 30.sp, color = AimobixColors.TextSecondary)
                                Text(
                                    text = if (query.isNotBlank()) {
                                        if (isFa) "نتیجه‌ای برای «$searchQuery» نبود" else "No match for «$searchQuery»"
                                    } else if (isFa) "هنوز کانفیگی در کش نیست — «به‌روزرسانی تلگرام» بزنید" else "No configs cached yet — tap «Telegram update»",
                                    fontSize = 12.sp,
                                    color = AimobixColors.TextSecondary,
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(visible, key = { it.tag }) { item ->
                                SlipnetConfigRow(
                                    item = item,
                                    isSelected = item.tag == selectedTag,
                                    isRowTesting = item.isTesting || item.tag in testingTags,
                                    isFa = isFa,
                                    onSelect = { onSelectConfig(item.tag) },
                                    onTest = { onTestSingle(item.tag) },
                                )
                            }
                        }
                    }
                }

                1 -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 4.dp)
                        .padding(bottom = 24.dp),
                ) {
                    // «اسکن رزولور DNS» — the one control that always existed in the
                    // engine but lost its only entry point in the tab redesign.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF312E81).copy(alpha = 0.45f))
                            .border(0.9.dp, Color(0xFF818CF8).copy(alpha = 0.6f), RoundedCornerShape(14.dp))
                            .clickable { onOpenDnsScanner() }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Text(text = "📡", fontSize = 16.sp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isFa) "اسکن رزولور DNS" else "DNS resolver scan",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                            )
                            Text(
                                text = if (isFa) "پیدا کردن DNSهایی که از فیلترینگ رد می‌شوند (برای vaydns/dnstt لازم است)" else "Find resolvers that pass the filter — required for vaydns/dnstt",
                                fontSize = 8.5.sp,
                                color = Color.White.copy(alpha = 0.7f),
                            )
                        }
                        Text(text = if (isFa) "›" else ">", fontSize = 16.sp, color = Color.White)
                    }
                    SlipnetSettingsPanel(
                        language = language,
                        onChanged = onSlipnetSettingsChanged,
                    )
                }

                else -> {}
            }
        }

        if (telegramUpdateDialogOpen) {
            TelegramUpdateDialog(
                isFa = isFa,
                onConfirm = {
                    telegramUpdateDialogOpen = false
                    refreshNow()
                },
                onDismiss = { telegramUpdateDialogOpen = false },
            )
        }
        if (deleteFailedDialogOpen) {
            val failedTags = configs.filter { it.consecutiveFailures > 0 }.map { it.tag }.toSet()
            DeleteFailedDialog(
                count = failedTags.size,
                isFa = isFa,
                onConfirm = {
                    deleteFailedDialogOpen = false
                    if (failedTags.isNotEmpty()) onDeleteFailed(failedTags)
                },
                onDismiss = { deleteFailedDialogOpen = false },
            )
        }
    }
}

/** One config row: status dot + name/host + latency/test + select. */
@Composable
private fun SlipnetConfigRow(
    item: ServerConfigItem,
    isSelected: Boolean,
    isRowTesting: Boolean,
    isFa: Boolean,
    onSelect: () -> Unit,
    onTest: () -> Unit,
) {
    val status = item.status
    val dotColor = when (status) {
        ServerProbeStatus.ONLINE_FAST -> AimobixColors.ConnectedGreen
        ServerProbeStatus.ONLINE_SLOW -> Color(0xFFFFD166)
        ServerProbeStatus.FAILED -> Color(0xFFFF5C5C)
        ServerProbeStatus.TESTING -> AimobixColors.AmberGold
        ServerProbeStatus.UNTESTED -> Color.White.copy(alpha = 0.28f)
    }
    val isEnc = item.protocolBadge.uppercase().contains("ENC")
    val delayText = when {
        isRowTesting -> "…"
        item.delayMs > 0 -> "${item.delayMs}ms"
        status == ServerProbeStatus.FAILED -> if (isFa) "ناموفق" else "fail"
        // ENC profiles need the upstream config key; without it (or past the 12-config
        // verify budget) we simply never ran a probe — saying «untested» would hide that.
        isEnc -> if (isFa) "نیازمند کلید" else "needs key"
        else -> if (isFa) "بدون تست" else "untested"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (isSelected) AimobixColors.ConnectedGreen.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.045f))
            .border(
                if (isSelected) 1.1.dp else 0.7.dp,
                if (isSelected) AimobixColors.ConnectedGreen.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.12f),
                RoundedCornerShape(14.dp),
            )
            .clickable { onSelect() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        // Status dot / spinner
        Box(modifier = Modifier.size(10.dp), contentAlignment = Alignment.Center) {
            if (isRowTesting) {
                CircularProgressIndicator(
                    color = AimobixColors.AmberGold,
                    strokeWidth = 1.6.dp,
                    modifier = Modifier.size(10.dp),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.serverName.ifBlank { item.serverHost },
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = AimobixColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = item.protocolBadge.ifBlank { "?" },
                    fontSize = 8.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (item.protocolBadge.uppercase().contains("ENC")) Color(0xFFC4B5FD) else AimobixColors.ConnectedGreen,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.White.copy(alpha = 0.07f))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
                Text(
                    text = buildString {
                        append(item.serverHost)
                        if (item.serverPort > 0) append(":${item.serverPort}")
                    },
                    fontSize = 8.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = AimobixColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = delayText,
            fontSize = 9.5.sp,
            fontFamily = FontFamily.Monospace,
            color = when (status) {
                ServerProbeStatus.ONLINE_FAST -> AimobixColors.ConnectedGreen
                ServerProbeStatus.FAILED -> Color(0xFFFF8A8A)
                else -> AimobixColors.TextSecondary
            },
            maxLines = 1,
        )
        // Per-row real test button
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(AimobixColors.AmberGold.copy(alpha = 0.16f))
                .border(0.7.dp, AimobixColors.AmberGold.copy(alpha = 0.45f), CircleShape)
                .clickable(enabled = !isRowTesting) { onTest() },
            contentAlignment = Alignment.Center,
        ) {
            Text(text = "⚡", fontSize = 12.sp)
        }
        if (isSelected) {
            Icon(
                painter = painterResource(R.drawable.ic_ui_check),
                contentDescription = if (isFa) "انتخاب‌شده" else "selected",
                tint = AimobixColors.ConnectedGreen,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}
/** Live «who passed / who failed» feed for the current/last sweep — every probe
 * event lands here as it happens, so a 277-config test is watchable instead of a
 * silent spinner. */
@Composable
private fun SlipnetLiveTestStrip(entries: List<String>, isFa: Boolean) {
    if (entries.isEmpty()) return
    val ok = entries.count { it.startsWith("✓") }
    val fail = entries.count { it.startsWith("✗") }
    val scroll = rememberScrollState()
    LaunchedEffect(entries.size) { scroll.animateScrollTo(scroll.maxValue) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF10141F).copy(alpha = 0.92f))
            .border(0.7.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = if (isFa) "آزمایش زنده" else "Live test",
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.AmberGold,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "✓ $ok · ✗ $fail",
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.TextSecondary,
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(
                modifier = Modifier
                    .heightIn(max = 84.dp)
                    .verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                entries.takeLast(8).forEach { line ->
                    val color = when {
                        line.startsWith("✓") -> AimobixColors.ConnectedGreen
                        line.startsWith("✗") -> Color(0xFFFF6B6B)
                        line.startsWith("آغاز") || line.startsWith("پایان") -> AimobixColors.AmberGold
                        else -> Color.White.copy(alpha = 0.7f)
                    }
                    Text(
                        text = line,
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        color = color,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
/** "به‌روزرسانی تلگرام" — VPN-first gate, per user request. Explains the one
 * requirement (a reachable t.me, via any VPN) and starts the full sync on confirm. */
@Composable
private fun TelegramUpdateDialog(
    isFa: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = if (isFa) "به‌روزرسانی تلگرام" else "Telegram update") },
        text = {
            Text(
                text = if (isFa) {
                    "کانفیگ‌ها داخل کانال‌های تلگرام‌اند. اول VPN را روشن کنید — چه داخل همین برنامه (Mozilla / Tor / SlipNet متصل باشند) چه یک VPN خارجی بیرون برنامه. بعد از روشن شدن، تلگرام در دسترس می‌شود و همگام‌سازی شروع می‌شود و همه‌ی کانال‌های پیکربندی را برای شما می‌خواند."
                } else {
                    "The configs live in Telegram channels. Switch a VPN on first — either inside this app (Mozilla / Tor / SlipNet connected) or an external VPN — then confirm and every known config channel will be fetched."
                },
                fontSize = 12.sp,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = if (isFa) "VPN روشن است — شروع کن" else "VPN is on — start")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = if (isFa) "انصراف" else "Cancel")
            }
        },
    )
}

/** Asks before deleting failing configs — nothing is removed without consent. */
@Composable
private fun DeleteFailedDialog(
    count: Int,
    isFa: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = if (isFa) "حذف کانفیگ‌های منفی؟" else "Delete failing configs?") },
        text = {
            Text(
                text = if (isFa) {
                    "$count کانفیگ تست را رد کردند (منفی زدند). آن‌ها را حذف کنیم؟ ممکن است در همگام‌سازی بعدی دوباره از منابع اضافه شوند."
                } else {
                    "$count config(s) failed the tests. Delete them? They may re-appear after the next sync."
                },
                fontSize = 12.sp,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = if (isFa) "حذف $count کانفیگ" else "Delete $count")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = if (isFa) "نگه دار" else "Keep")
            }
        },
    )
}
