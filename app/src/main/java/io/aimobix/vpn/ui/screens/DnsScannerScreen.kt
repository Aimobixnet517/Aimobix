package io.aimobix.vpn.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.engine.dnsscanner.DnsCategory
import io.aimobix.vpn.engine.dnsscanner.DnsPerfGrade
import io.aimobix.vpn.engine.dnsscanner.DnsPreCheckStatus
import io.aimobix.vpn.engine.dnsscanner.DnsResultItem
import io.aimobix.vpn.engine.dnsscanner.DnsScanPhase
import io.aimobix.vpn.engine.dnsscanner.DnsScannerEngine
import io.aimobix.vpn.engine.dnsscanner.XboxDomains
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.ui.components.DnsGlassBadge
import io.aimobix.vpn.ui.components.RefreshGlassGlyph
import io.aimobix.vpn.ui.components.glassSurface
import io.aimobix.vpn.ui.theme.AimobixColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dedicated, clean, spacious, uncluttered layout for the isolated **DNS Scanner** method.
 * Strictly organized into 3 calm Liquid Glass zones:
 *  1. Top Info & Xbox Console Scope + Direct-Internet Pre-Check card (with explicit confirmation
 *     prompt when the user's current internet already responds).
 *  2. Middle Start/Stop control bar + ONLY the two requested summary counters (`جواب‌داده` & `ضدتحریم`).
 *  3. Bottom Live Tabbed Results card (`ضدتحریم` vs `عادی`) streaming clean hits instantly as tested.
 */
@Composable
fun DnsScannerScreen(
    language: AppLanguage,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val isFa = language == AppLanguage.FA
    val state by DnsScannerEngine.state.collectAsState()

    var activeTab by remember { mutableStateOf(DnsCategory.ANTI_SANCTION) }

    LaunchedEffect(Unit) {
        DnsScannerEngine.ensureInitialized(context)
    }

    val isBusy = state.phase == DnsScanPhase.SCANNING ||
        state.phase == DnsScanPhase.PRECHECKING ||
        state.phase == DnsScanPhase.UPDATING_SOURCES

    val infinite = rememberInfiniteTransition(label = "dnsScanSpin")
    val spin by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
        label = "refreshSpin",
    )

    val displayedResults = if (activeTab == DnsCategory.ANTI_SANCTION) {
        state.antiSanctionResults
    } else {
        state.normalResults
    }

    val updatedText = remember(state.lastUpdatedEpochMs, isFa) {
        if (state.lastUpdatedEpochMs <= 0L) {
            if (isFa) "آماده به‌روزرسانی روزانه" else "Ready for daily sync"
        } else {
            val fmt = SimpleDateFormat("MM/dd HH:mm", Locale.US).format(Date(state.lastUpdatedEpochMs))
            if (isFa) "بروزشده: $fmt" else "Updated: $fmt"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ─── ZONE 1: Clean Description, Xbox Scope & Daily Auto-Update ───
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassSurface(
                    shape = RoundedCornerShape(24.dp),
                    topAlpha = 0.14f,
                    bottomAlpha = 0.04f,
                    borderTopAlpha = 0.34f,
                    borderBottomAlpha = 0.10f,
                    accentTint = AimobixColors.ConnectedGreen,
                    tintColor = Color(0xFF0E1320),
                    tintAlpha = 0.86f,
                )
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    DnsGlassBadge(size = 38.dp)
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = if (isFa) "اسکنر دی‌ان‌اس" else "DNS Scanner",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = AimobixColors.TextPrimary,
                            )
                            Text(
                                text = "Xbox",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = AimobixColors.ConnectedGreen,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(AimobixColors.ConnectedGreen.copy(alpha = 0.16f))
                                    .border(0.7.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.45f), RoundedCornerShape(percent = 50))
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                        Text(
                            text = updatedText,
                            fontSize = 10.5.sp,
                            color = AimobixColors.TextSecondary,
                            maxLines = 1,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(0.8.dp, Color.White.copy(alpha = 0.20f), CircleShape)
                        .clickable(enabled = !state.isUpdatingSources) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            DnsScannerEngine.triggerManualSourceRefresh(context)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(modifier = Modifier.graphicsLayer { rotationZ = if (state.isUpdatingSources) spin else 0f }) {
                        RefreshGlassGlyph(tint = AimobixColors.AmberGold, size = 15.dp)
                    }
                }
            }

            Text(
                text = if (isFa) {
                    "تست واقعی و فوق‌سریع روی دامنه‌های اصلی کنسول Xbox (ورود، XSTS، لایسنس و مولتی‌پلیر ${XboxDomains.ALL_CONSOLE_ENDPOINTS.size} آدرس). سرورهای مخرب، مرده و هایجک‌شده خودکار حذف می‌شوند و لیست از منابع اینترنتی به‌صورت روزانه به‌روزرسانی می‌گردد."
                } else {
                    "Fast live test across real Xbox console endpoints (${XboxDomains.ALL_CONSOLE_ENDPOINTS.size} auth, XSTS, licensing & multiplayer hosts). Malicious, hijacking & dead resolvers are filtered out automatically with daily source sync."
                },
                fontSize = 11.2.sp,
                lineHeight = 16.5.sp,
                color = AimobixColors.TextSecondary,
            )

            // Pre-check status pill (only visible when checking or after a pre-check ran)
            AnimatedVisibility(visible = state.preCheck.status != DnsPreCheckStatus.IDLE) {
                val pre = state.preCheck
                val (accent, msg) = when (pre.status) {
                    DnsPreCheckStatus.CHECKING -> AimobixColors.AmberGold to (
                        if (isFa) "در حال بررسی پاسخ‌دهی اینترنت فعلی شما به دامنه‌های کنسول Xbox…"
                        else "Checking whether your current internet reaches Xbox console endpoints…"
                        )
                    DnsPreCheckStatus.BLOCKED -> Color(0xFFFF8A65) to (
                        if (isFa) "اینترنت فعلی شما به دامنه‌های کنسول Xbox پاسخ نداد (${pre.respondedCount}/${pre.totalChecked}) — اسکن به‌صورت خودکار شروع شد."
                        else "Your current internet did NOT reach Xbox endpoints (${pre.respondedCount}/${pre.totalChecked}) — scanning started automatically."
                        )
                    DnsPreCheckStatus.RESPONDING -> AimobixColors.ConnectedGreen to (
                        if (isFa) "اینترنت فعلی شما هم‌اکنون به دامنه‌های کنسول Xbox پاسخ می‌دهد (${pre.respondedCount}/${pre.totalChecked} • ${pre.sampleLatencyMs}ms)."
                        else "Your current internet already reaches Xbox endpoints (${pre.respondedCount}/${pre.totalChecked} • ${pre.sampleLatencyMs}ms)."
                        )
                    DnsPreCheckStatus.IDLE -> Color.Transparent to ""
                }
                if (msg.isNotBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(accent.copy(alpha = 0.12f))
                            .border(0.75.dp, accent.copy(alpha = 0.42f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 11.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = msg,
                            fontSize = 11.sp,
                            lineHeight = 15.5.sp,
                            color = accent,
                            fontWeight = FontWeight.Medium,
                        )
                        if (state.phase == DnsScanPhase.AWAITING_CONFIRM) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(percent = 50))
                                        .background(AimobixColors.ConnectedGreen.copy(alpha = 0.24f))
                                        .border(0.9.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.65f), RoundedCornerShape(percent = 50))
                                        .clickable {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            DnsScannerEngine.confirmAndStartScan(context)
                                        }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (isFa) "تایید و شروع اسکن" else "Start anyway",
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = AimobixColors.ConnectedGreen,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(percent = 50))
                                        .background(Color.White.copy(alpha = 0.08f))
                                        .border(0.8.dp, Color.White.copy(alpha = 0.20f), RoundedCornerShape(percent = 50))
                                        .clickable { DnsScannerEngine.cancelConfirmation() }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (isFa) "لغو" else "Cancel",
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = AimobixColors.TextPrimary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // ─── ZONE 2: Start / Stop Control Bar + ONLY 2 Counters (Responded & Anti-Sanction) ───
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassSurface(
                    shape = RoundedCornerShape(22.dp),
                    topAlpha = 0.14f,
                    bottomAlpha = 0.04f,
                    borderTopAlpha = 0.34f,
                    borderBottomAlpha = 0.10f,
                    accentTint = AimobixColors.AmberGold,
                    tintColor = Color(0xFF0E1320),
                    tintAlpha = 0.86f,
                )
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Start / Stop button
                val btnBg = if (isBusy) {
                    Brush.horizontalGradient(listOf(Color(0xFFEF4444).copy(alpha = 0.86f), Color(0xFFB91C1C).copy(alpha = 0.86f)))
                } else {
                    Brush.horizontalGradient(listOf(AimobixColors.ActivePalette.bright, AimobixColors.ActivePalette.primary))
                }
                val btnFg = if (isBusy) Color.White else AimobixColors.OnPrimary
                Row(
                    modifier = Modifier
                        .weight(1.25f)
                        .height(44.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(btnBg)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (isBusy) DnsScannerEngine.stopScan()
                            else DnsScannerEngine.startWithPreCheck(context)
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            color = btnFg,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(
                        text = when {
                            isBusy -> if (isFa) "توقف اسکن" else "Stop Scan"
                            else -> if (isFa) "شروع اسکن" else "Start Scan"
                        },
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = btnFg,
                    )
                }

                // Counter 1: Responded ONLY
                SummaryCounterPill(
                    label = if (isFa) "جواب‌داده" else "Responded",
                    value = state.respondedCount,
                    accent = Color(0xFF60A5FA),
                    modifier = Modifier.weight(0.9f),
                )

                // Counter 2: Anti-Sanction ONLY
                SummaryCounterPill(
                    label = if (isFa) "ضدتحریم" else "Anti-Sanction",
                    value = state.antiSanctionCount,
                    accent = AimobixColors.ConnectedGreen,
                    modifier = Modifier.weight(0.9f),
                )
            }

            if (isBusy) {
                val frac = if (state.totalToTest > 0) (state.testedCount.toFloat() / state.totalToTest.toFloat()).coerceIn(0f, 1f) else 0f
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(Color.White.copy(alpha = 0.08f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(frac.coerceAtLeast(0.06f))
                            .height(4.dp)
                            .clip(RoundedCornerShape(percent = 50))
                            .background(
                                Brush.horizontalGradient(
                                    listOf(AimobixColors.AmberGold, AimobixColors.ConnectedGreen)
                                )
                            ),
                    )
                }
            }
        }

        // ─── ZONE 3: Clean Live Tabbed Results Box (Anti-Sanction / Normal) ───
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .glassSurface(
                    shape = RoundedCornerShape(24.dp),
                    topAlpha = 0.13f,
                    bottomAlpha = 0.04f,
                    borderTopAlpha = 0.32f,
                    borderBottomAlpha = 0.10f,
                    accentTint = if (activeTab == DnsCategory.ANTI_SANCTION) AimobixColors.ConnectedGreen else Color(0xFF60A5FA),
                    tintColor = Color(0xFF0C101C),
                    tintAlpha = 0.90f,
                )
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DnsTabPill(
                    label = if (isFa) "ضدتحریم" else "Anti-Sanction",
                    count = state.antiSanctionCount,
                    selected = activeTab == DnsCategory.ANTI_SANCTION,
                    accent = AimobixColors.ConnectedGreen,
                    modifier = Modifier.weight(1f),
                    onClick = { activeTab = DnsCategory.ANTI_SANCTION },
                )
                DnsTabPill(
                    label = if (isFa) "عادی" else "Normal",
                    count = state.normalResults.size,
                    selected = activeTab == DnsCategory.NORMAL,
                    accent = Color(0xFF60A5FA),
                    modifier = Modifier.weight(1f),
                    onClick = { activeTab = DnsCategory.NORMAL },
                )
            }

            if (displayedResults.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = when {
                            isBusy && activeTab == DnsCategory.ANTI_SANCTION ->
                                if (isFa) "در حال جستجوی زنده سرورهای ضدتحریم سالم…" else "Searching live for verified anti-sanction DNS…"
                            isBusy ->
                                if (isFa) "در حال یافتن دی‌ان‌اس‌های عادی سالم…" else "Scanning clean normal DNS resolvers…"
                            state.phase == DnsScanPhase.DONE && activeTab == DnsCategory.ANTI_SANCTION ->
                                if (isFa) "روی این اینترنت سرور ضدتحریم تاییدشده‌ای پیدا نشد" else "No verified anti-sanction DNS matched on this network"
                            state.phase == DnsScanPhase.DONE ->
                                if (isFa) "نتیجه‌ای در این تب ثبت نشد" else "No results in this tab"
                            else ->
                                if (isFa) "برای شروع بررسی، دکمه «شروع اسکن» را بزنید" else "Tap Start Scan to check your line & discover DNS servers"
                        },
                        fontSize = 12.sp,
                        color = AimobixColors.TextSecondary,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    items(displayedResults, key = { "${it.category.name}_${it.ip}" }) { item ->
                        DnsResultRow(
                            item = item,
                            isFa = isFa,
                            onCopy = {
                                val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cb?.setPrimaryClip(ClipData.newPlainText("Aimobix DNS", item.ip))
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                Toast.makeText(
                                    context,
                                    if (isFa) "کپی شد: ${item.ip}" else "Copied: ${item.ip}",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SummaryCounterPill(
    label: String,
    value: Int,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .height(44.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = 0.11f))
            .border(0.75.dp, accent.copy(alpha = 0.34f), RoundedCornerShape(14.dp)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "$value",
            fontSize = 14.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            color = accent,
            lineHeight = 16.sp,
        )
        Text(
            text = label,
            fontSize = 9.5.sp,
            color = AimobixColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DnsTabPill(
    label: String,
    count: Int,
    selected: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.05f))
            .border(
                width = if (selected) 1.dp else 0.7.dp,
                color = if (selected) accent.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.12f),
                shape = RoundedCornerShape(percent = 50),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text = label,
            fontSize = 11.8.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) accent else AimobixColors.TextSecondary,
            maxLines = 1,
        )
        if (count > 0) {
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "$count",
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = if (selected) accent else AimobixColors.TextSecondary,
                modifier = Modifier
                    .clip(RoundedCornerShape(percent = 50))
                    .background(Color.White.copy(alpha = 0.10f))
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun DnsResultRow(
    item: DnsResultItem,
    isFa: Boolean,
    onCopy: () -> Unit,
) {
    val gradeColor = when (item.grade) {
        DnsPerfGrade.EXCELLENT -> AimobixColors.ConnectedGreen
        DnsPerfGrade.GOOD -> Color(0xFF60A5FA)
        DnsPerfGrade.FAIR -> AimobixColors.AmberGold
        DnsPerfGrade.SLOW -> Color(0xFFFF8A65)
    }
    val activeBars = when (item.grade) {
        DnsPerfGrade.EXCELLENT -> 4
        DnsPerfGrade.GOOD -> 3
        DnsPerfGrade.FAIR -> 2
        DnsPerfGrade.SLOW -> 1
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White.copy(alpha = 0.05f))
            .border(0.7.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(14.dp))
            .clickable(onClick = onCopy)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = item.ip,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = AimobixColors.TextPrimary,
                )
                if (item.tlsVerified) {
                    Text(
                        text = "TLS",
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.ConnectedGreen,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(AimobixColors.ConnectedGreen.copy(alpha = 0.18f))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            Text(
                text = buildString {
                    append(item.providerName.ifBlank { item.sourceName.ifBlank { "DNS" } })
                    append(" • ")
                    append("${item.domainsPassed}/${item.domainsTotal}")
                },
                fontSize = 10.2.sp,
                color = AimobixColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Crisp 4-bar visual performance meter
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                for (i in 1..4) {
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .height((4 + i * 3).dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(
                                if (i <= activeBars) gradeColor else Color.White.copy(alpha = 0.14f)
                            ),
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "${item.pingMs} ms",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = gradeColor,
                )
                Text(
                    text = if (isFa) item.grade.labelFa else item.grade.labelEn,
                    fontSize = 9.5.sp,
                    color = gradeColor.copy(alpha = 0.88f),
                )
            }
        }
    }
}
