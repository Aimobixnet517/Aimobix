package io.aimobix.vpn.ui.components

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.lantern.LanternEngine
import io.aimobix.vpn.engine.proton.ProtonEngine
import io.aimobix.vpn.engine.proton.ProtonUiState
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.MozillaSettings
import io.aimobix.vpn.model.ProtonSettings
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.mozilla.MozillaEngine
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Dedicated per-method settings sheet opened from HomeScreen.
 * NOTE: Global **Split Tunnel (Apps)** was moved to app-wide Settings (`SettingsScreen`)
 * so every method shares one unified Split Tunnel policy automatically.
 *
 *  - Lantern: Smart Routing (`.ir` domain bypass)
 *  - Proton VPN: Transport Mode (Auto Race / Stealth TLS 443 / UDP), IP Priority (Auto IPv6-first / IPv6 / IPv4),
 *    NetShield level, Moderate NAT, Allow LAN, MTU override, Persistent Keepalive,
 *    Free-only / Hide high-load / IPv6-only filters, Sync IPv6, Renew WG cert, Reset route cache,
 *    Re-login, Import `.conf`, Sign out (zero cosmetic toggles!)
 */
@Composable
fun MethodSettingsSheet(
    visible: Boolean,
    activeMethod: VpnMethodDescriptor,
    language: AppLanguage,
    smartRouting: Boolean,
    protonSettings: ProtonSettings,
    protonState: ProtonUiState,
    isProtonConnected: Boolean = false,
    mozillaSettings: MozillaSettings,
    onUpdateMozillaSettings: (MozillaSettings) -> Unit,
    copy: AimobixCopy,
    onToggleSmartRouting: (Boolean) -> Unit,
    onUpdateProtonSettings: (ProtonSettings) -> Unit,
    onOpenProtonAuth: () -> Unit,
    onImportProtonConfig: () -> Unit,
    onLogoutProton: () -> Unit,
    onSyncProtonIpv6: () -> Unit = {},
    onRenewProtonCert: () -> Unit = {},
    onResetProtonRoutes: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dragOffsetY = remember { Animatable(0f) }
    val dismissThresholdPx = with(density) { 100.dp.toPx() }

    LaunchedEffect(visible) {
        if (visible) dragOffsetY.snapTo(0f)
    }

    val methodTitle = "${activeMethod.localizedName(language)} — ${copy.methodSettingsTab}"
    val isProton = activeMethod.id == ProtonEngine.ID

    if (visible) {
        BackHandler { onDismiss() }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200)),
        exit = fadeOut(tween(170)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.74f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        )
    }

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(
            initialOffsetY = { it },
            animationSpec = spring(dampingRatio = 0.80f, stiffness = Spring.StiffnessMediumLow),
        ) + fadeIn(tween(200)),
        exit = slideOutVertically(
            targetOffsetY = { it },
            animationSpec = tween(200),
        ) + fadeOut(tween(160)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, bottom = 104.dp, top = 72.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 580.dp)
                    .graphicsLayer { translationY = dragOffsetY.value.coerceAtLeast(0f) }
                    .glassSurface(
                        shape = RoundedCornerShape(30.dp),
                        topAlpha = 0.14f,
                        bottomAlpha = 0.05f,
                        borderTopAlpha = 0.40f,
                        borderBottomAlpha = 0.12f,
                        accentTint = if (isProton) Color(0xFF8B5CF6) else AimobixColors.AmberMid,
                        borderWidth = 1.05.dp,
                        tintColor = Color(0xFF0C0F1A),
                        tintAlpha = 0.95f,
                    )
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragEnd = {
                                scope.launch {
                                    if (dragOffsetY.value > dismissThresholdPx) onDismiss()
                                    else dragOffsetY.animateTo(0f, spring(dampingRatio = 0.70f))
                                }
                            },
                            onDragCancel = {
                                scope.launch { dragOffsetY.animateTo(0f, spring(dampingRatio = 0.7f)) }
                            },
                            onVerticalDrag = { change, dragAmount ->
                                val next = (dragOffsetY.value + dragAmount).coerceAtLeast(0f)
                                change.consume()
                                scope.launch { dragOffsetY.snapTo(next) }
                            },
                        )
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 12.dp)
                        .width(42.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.34f)),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        RoutingGlassBadge(size = 34.dp)
                        Text(
                            text = methodTitle,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = AimobixColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.10f))
                            .border(0.8.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_ui_close),
                            contentDescription = copy.close,
                            tint = AimobixColors.TextPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (activeMethod.id == LanternEngine.ID) {
                        // Lantern-specific method settings (Split Tunnel lives in global Settings!)
                        MethodToggleCard(
                            title = copy.smartRouting,
                            subtitle = copy.smartRoutingDesc,
                            checked = smartRouting,
                            onCheckedChange = onToggleSmartRouting,
                        )
                        Text(
                            text = copy.splitTunnelDesc,
                            fontSize = 11.sp,
                            color = AimobixColors.TextSecondary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.White.copy(alpha = 0.05f))
                                .padding(12.dp),
                        )
                    } else if (isProton) {
                        // Proton-specific Method Settings (100% genuinely wired — zero cosmetic toggles)
                        val isFa = language == AppLanguage.FA
                        val ctx = LocalContext.current

                        // Live IPv6 Stealth readiness badge
                        val v6Ready = protonState.ipv6ReadyCount
                        val wgTotal = protonState.wgReadyCount
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (v6Ready > 0) AimobixColors.ConnectedGreen.copy(alpha = 0.14f)
                                    else AimobixColors.AmberGold.copy(alpha = 0.14f)
                                )
                                .border(
                                    0.8.dp,
                                    if (v6Ready > 0) AimobixColors.ConnectedGreen.copy(alpha = 0.4f)
                                    else AimobixColors.AmberGold.copy(alpha = 0.4f),
                                    RoundedCornerShape(14.dp),
                                )
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = when {
                                    v6Ready > 0 && isFa -> "IPv6 Stealth آماده: $v6Ready از $wgTotal سرور WireGuard"
                                    v6Ready > 0 -> "IPv6 Stealth ready: $v6Ready / $wgTotal WireGuard servers"
                                    isFa -> "سرورهای فعلی هنوز آدرس IPv6 ندارند — برای دریافت روی «به‌روزرسانی IPv6» بزنید"
                                    else -> "No EntryIPv6 cached yet — tap Sync IPv6 below to enable Stealth over IPv6"
                                },
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (v6Ready > 0) AimobixColors.ConnectedGreen else AimobixColors.AmberGold,
                            )
                        }

                        // Transport Mode (actually drives ProtonStealthRelay lanes)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF141826).copy(alpha = 0.90f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                                .padding(13.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (isFa) "حالت پروتکل / انتقال" else "Protocol / Transport",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                listOf(
                                    "auto" to (if (isFa) "خودکار" else "Auto Race"),
                                    "stealth" to "Stealth 443",
                                    "udp" to "WG UDP",
                                ).forEach { (mode, label) ->
                                    MethodChip(
                                        label = label,
                                        selected = protonSettings.transportMode == mode,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onUpdateProtonSettings(protonSettings.copy(transportMode = mode)) },
                                    )
                                }
                            }
                            Text(
                                text = if (isFa) {
                                    "Stealth ترافیک WireGuard را درون TLS پورت ۴۴۳ پنهان می‌کند تا فیلتر UDP دور زده شود. OpenVPN UDP/TCP هم درون برنامه قابل اتصال است؛ برای خروجی .ovpn ردیف را نگه دارید."
                                } else {
                                    "Stealth wraps WireGuard inside TLS on TCP 443 to bypass UDP filtering. OpenVPN UDP/TCP are also supported in-app; long-press a server row to export its .ovpn profile."
                                },
                                fontSize = 10.5.sp,
                                color = AimobixColors.TextSecondary,
                            )
                        }

                        // OpenVPN Split-Relay: direct TCP 443 with uncuttable opening bytes
                        MethodToggleCard(
                            title = if (isFa) "محافظ Split-Relay (اوپن‌وی‌پی‌ان)" else "OpenVPN Split-Relay shield",
                            subtitle = if (isFa) {
                                "اتصال مستقیم TCP443 بدون هیچ واسطه‌ای؛ بایت‌های اول TLS با برش‌های تصادفی تا از فیلتر عبور کنند"
                            } else {
                                "Direct TCP 443 with no middleman — opening TLS bytes split at random offsets to pass the filter"
                            },
                            checked = protonSettings.openvpnRelay,
                            onCheckedChange = { onUpdateProtonSettings(protonSettings.copy(openvpnRelay = it)) },
                        )

                        // IP Version Priority (actually drives ProtonStealthRelay IPv6 vs IPv4 lanes)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF141826).copy(alpha = 0.90f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                                .padding(13.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (isFa) "اولویت نسخه IP" else "IP Version Priority",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.TextPrimary,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                listOf(
                                    "auto" to (if (isFa) "IPv6 اول" else "IPv6 first"),
                                    "ipv6" to (if (isFa) "فقط IPv6" else "IPv6 only"),
                                    "ipv4" to (if (isFa) "فقط IPv4" else "IPv4 only"),
                                ).forEach { (mode, label) ->
                                    MethodChip(
                                        label = label,
                                        selected = protonSettings.ipMode == mode,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onUpdateProtonSettings(protonSettings.copy(ipMode = mode)) },
                                    )
                                }
                            }
                        }

                        // NetShield (sent in WG cert Features & OpenVPN profile)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF141826).copy(alpha = 0.90f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                                .padding(13.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = copy.protonNetShield,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                listOf(
                                    0 to (if (isFa) "خاموش" else "Off"),
                                    1 to (if (isFa) "بدافزار" else "Malware"),
                                    2 to (if (isFa) "تبلیغ+بدافزار" else "Ads+Malware"),
                                ).forEach { (lvl, label) ->
                                    MethodChip(
                                        label = label,
                                        selected = protonSettings.netShieldLevel == lvl,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onUpdateProtonSettings(protonSettings.copy(netShieldLevel = lvl)) },
                                    )
                                }
                            }
                            Text(
                                text = if (isFa) "پس از تغییر، برای اعمال آنی روی WireGuard دکمه «تمدید گواهی» را بزنید."
                                else "Sent in WG certificate Features & .ovpn; tap Renew Cert to apply immediately.",
                                fontSize = 10.sp,
                                color = AimobixColors.TextSecondary,
                            )
                        }

                        MethodToggleCard(
                            title = if (isFa) "شتاب‌دهنده VPN (SplitTCP)" else "VPN Accelerator (SplitTCP)",
                            subtitle = if (isFa) "در Features گواهی WireGuard ارسال می‌شود (پس از تغییر «تمدید گواهی» بزنید)"
                            else "Sent in WireGuard certificate Features (tap Renew Cert to apply)",
                            checked = protonSettings.vpnAccelerator,
                            onCheckedChange = { onUpdateProtonSettings(protonSettings.copy(vpnAccelerator = it)) },
                        )

                        MethodToggleCard(
                            title = copy.protonModerateNat,
                            subtitle = copy.protonModerateNatDesc,
                            checked = protonSettings.moderateNat,
                            onCheckedChange = { onUpdateProtonSettings(protonSettings.copy(moderateNat = it)) },
                        )

                        MethodToggleCard(
                            title = if (isFa) "دسترسی به شبکه محلی (Allow LAN)" else "Allow LAN traffic",
                            subtitle = if (isFa) "عبور مستقیم رنج‌های شبکه داخلی (10/8، 172.16/12، 192.168/16)"
                            else "Bypass RFC1918 LAN ranges while keeping Proton DNS 10.2.0.1 routed",
                            checked = protonSettings.allowLan,
                            onCheckedChange = { onUpdateProtonSettings(protonSettings.copy(allowLan = it)) },
                        )

                        // MTU Override (really applied in WireGuard [Interface] MTU)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF141826).copy(alpha = 0.90f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                                .padding(13.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "MTU",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.TextPrimary,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(
                                    0 to (if (isFa) "خودکار" else "Auto"),
                                    1280 to "1280",
                                    1340 to "1340",
                                    1420 to "1420",
                                ).forEach { (mtuVal, label) ->
                                    MethodChip(
                                        label = label,
                                        selected = protonSettings.mtuOverride == mtuVal,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onUpdateProtonSettings(protonSettings.copy(mtuOverride = mtuVal)) },
                                    )
                                }
                            }
                        }

                        // Persistent Keepalive (really applied in WireGuard [Peer] PersistentKeepalive)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF141826).copy(alpha = 0.90f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                                .padding(13.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = copy.protonKeepalive,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.TextPrimary,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(0 to (if (isFa) "خاموش" else "Off"), 15 to "15s", 25 to "25s", 30 to "30s").forEach { (sec, label) ->
                                    MethodChip(
                                        label = label,
                                        selected = protonSettings.persistentKeepaliveSec == sec,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onUpdateProtonSettings(protonSettings.copy(persistentKeepaliveSec = sec)) },
                                    )
                                }
                            }
                        }

                        // Real server list filters
                        MethodToggleCard(
                            title = if (isFa) "فقط سرورهای دارای IPv6 Stealth" else "IPv6 Stealth servers only",
                            subtitle = if (protonSettings.ipv6Only && v6Ready == 0) {
                                if (isFa) "هنوز هیچ سرور IPv6 دریافت نشده — ابتدا دکمه «به‌روزرسانی IPv6» را بزنید"
                                else "0 cached IPv6 nodes yet — tap Sync IPv6 below first"
                            } else {
                                if (isFa) "مخفی کردن سرورهایی که EntryIPv6 ندارند" else "Show only WireGuard nodes advertising EntryIPv6"
                            },
                            checked = protonSettings.ipv6Only,
                            onCheckedChange = { onUpdateProtonSettings(protonSettings.copy(ipv6Only = it)) },
                        )

                        MethodToggleCard(
                            title = copy.protonFreeOnly,
                            subtitle = "Tier 0",
                            checked = protonSettings.freeOnly,
                            onCheckedChange = { onUpdateProtonSettings(protonSettings.copy(freeOnly = it)) },
                        )

                        MethodToggleCard(
                            title = copy.protonHideHighLoad,
                            subtitle = "Load ≤ 80%",
                            checked = protonSettings.hideHighLoad,
                            onCheckedChange = { onUpdateProtonSettings(protonSettings.copy(hideHighLoad = it)) },
                        )

                        // Real Proton maintenance actions (Sync IPv6 / Renew WG Cert / Reset Route Cache)
                        if (protonState.isLoggedIn) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ActionPill(
                                    label = if (isFa) "به‌روزرسانی IPv6" else "Sync IPv6",
                                    color = AimobixColors.ConnectedGreen,
                                    modifier = Modifier.weight(1f),
                                    onClick = onSyncProtonIpv6,
                                )
                                ActionPill(
                                    label = if (isFa) "تمدید گواهی WG" else "Renew Cert",
                                    color = AimobixColors.AmberGold,
                                    modifier = Modifier.weight(1f),
                                    onClick = onRenewProtonCert,
                                )
                            }
                            ActionPill(
                                label = if (isFa) "پاک کردن کش مسیرهای Stealth / UDP" else "Reset Stealth / UDP Route Cache",
                                color = Color(0xFF60A5FA),
                                modifier = Modifier.fillMaxWidth(),
                                onClick = onResetProtonRoutes,
                            )
                        }

                        // OpenVPN UDP/TCP credentials card (sensitive clipboard + connect-first guard)
                        val hasAccountInfo = protonState.accountHint.isNotBlank() ||
                            protonState.openVpnUsername.isNotBlank() ||
                            protonState.openVpnPassword.isNotBlank()
                        val copyReady = protonState.isLoggedIn && (isProtonConnected || protonState.hasRealOvpnCert)
                        if (hasAccountInfo) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(Color(0xFF141826).copy(alpha = 0.90f))
                                    .border(0.8.dp, Color(0xFF8B5CF6).copy(alpha = 0.36f), RoundedCornerShape(18.dp))
                                    .padding(13.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = if (copyReady) copy.protonOvpnHint else copy.protonConnectFirstToCopy,
                                    fontSize = 10.5.sp,
                                    lineHeight = 14.sp,
                                    color = if (copyReady) Color(0xFFC4B5FD) else AimobixColors.AmberGold,
                                )
                                if (protonState.accountHint.isNotBlank()) {
                                    CredentialCopyRow(
                                        label = copy.protonConnectedAccount,
                                        value = protonState.accountEmail.ifBlank { protonState.accountHint },
                                        maskedByDefault = true,
                                        onCopy = {
                                            copySensitive(
                                                ctx,
                                                "Proton Account",
                                                protonState.accountEmail.ifBlank { protonState.accountHint },
                                                copy.copiedLabel,
                                            )
                                        },
                                    )
                                }
                                if (protonState.openVpnUsername.isNotBlank()) {
                                    CredentialCopyRow(
                                        label = copy.protonOvpnUsername,
                                        value = protonState.openVpnUsername,
                                        maskedByDefault = true,
                                        onCopy = {
                                            copySensitive(ctx, "Proton OpenVPN User", protonState.openVpnUsername, copy.copiedLabel)
                                        },
                                    )
                                }
                                if (protonState.openVpnPassword.isNotBlank()) {
                                    CredentialCopyRow(
                                        label = copy.protonOvpnPassword,
                                        value = protonState.openVpnPassword,
                                        maskedByDefault = true,
                                        onCopy = {
                                            copySensitive(ctx, "Proton OpenVPN Pass", protonState.openVpnPassword, copy.copiedLabel)
                                        },
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = copy.protonOvpnHint,
                                fontSize = 10.5.sp,
                                lineHeight = 14.sp,
                                color = AimobixColors.TextSecondary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color.White.copy(alpha = 0.05f))
                                    .padding(11.dp),
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ActionPill(
                                label = copy.protonAuthButton,
                                color = Color(0xFFA78BFA),
                                modifier = Modifier.weight(1f),
                                onClick = onOpenProtonAuth,
                            )
                            ActionPill(
                                label = copy.protonImportConfig,
                                color = AimobixColors.ConnectedGreen,
                                modifier = Modifier.weight(1f),
                                onClick = onImportProtonConfig,
                            )
                        }

                        if (protonState.isLoggedIn) {
                            ActionPill(
                                label = copy.protonLogout,
                                color = AimobixColors.ErrorRed,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = onLogoutProton,
                            )
                        }
                    } else if (activeMethod.id == MozillaEngine.ID) {
                        // Mozilla-specific Method Settings: every control writes the
                        // bundled core's own config (PUT /api/settings) — real, live.
                        val isFa = language == AppLanguage.FA
                        val ctx = LocalContext.current
                        val engine = remember { MethodRegistry.engineFor(MozillaEngine.ID) as? MozillaEngine }
                        var accounts by remember { mutableStateOf<List<MozillaEngine.AccountRow>>(emptyList()) }
                        var phaseCode by remember { mutableStateOf("") }
                        var formOpen by remember { mutableStateOf(false) }
                        var signIn by remember { mutableStateOf<MozillaEngine.SignInState?>(null) }
                        var fxEmail by remember { mutableStateOf("") }
                        var fxPassword by remember { mutableStateOf("") }
                        var answerText by remember { mutableStateOf("") }
                        var lastError by remember { mutableStateOf("") }
                        var signInBusy by remember { mutableStateOf(false) }
                        // Field states: seeded from the core's REAL config on open,
                        // then written back to prefs + core on every change.
                        var relayOn by remember { mutableStateOf(mozillaSettings.relayEnabled) }
                        var relayEch by remember { mutableStateOf(mozillaSettings.relayECH) }
                        var hello by remember { mutableStateOf(mozillaSettings.helloSplit) }
                        var relayDraft by remember { mutableStateOf(mozillaSettings.relayUrl) }

                        suspend fun refreshAccounts() {
                            val e = engine ?: return
                            e.listAccounts(ctx).onSuccess { accounts = it }
                                .onFailure { lastError = it.message.orEmpty() }
                            e.engineState(ctx).onSuccess { phaseCode = it.second }
                        }

                        LaunchedEffect(visible) {
                            if (visible && engine == null) return@LaunchedEffect
                            if (visible) {
                                // The core boots on demand (ensureCore in coreCall),
                                // so this works even before the first connect.
                                engine?.readNetworkSettings(ctx)?.getOrNull()?.let { core ->
                                    relayOn = core.relayEnabled
                                    relayEch = core.relayECH
                                    hello = core.helloSplit
                                    relayDraft = core.relayUrl
                                }
                                refreshAccounts()
                            }
                        }

                        // Poll the interactive FxA sign-in while the core works.
                        LaunchedEffect(signIn?.id, signIn?.step) {
                            val e = engine ?: return@LaunchedEffect
                            val id = signIn?.id ?: return@LaunchedEffect
                            if (id.isEmpty()) return@LaunchedEffect
                            var fails = 0
                            while (true) {
                                val s = signIn ?: break
                                if (s.id != id || s.step != "working") break
                                delay(1500)
                                val r = e.signInPoll(ctx, id).getOrNull()
                                if (r == null) {
                                    // Transient network failure: retry visibly instead
                                    // of silently freezing the dialog.
                                    fails++
                                    if (fails >= 3) {
                                        lastError = "poll failed: core unreachable"
                                        break
                                    }
                                    continue
                                }
                                fails = 0
                                signIn = r
                                if (r.isDone || r.isFailed) {
                                    refreshAccounts()
                                    break
                                }
                            }
                        }

                        // ---- Firefox Account (required by Mozilla before connecting) ----
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF141826).copy(alpha = 0.90f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                                .padding(13.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (isFa) "اکانت موزیلا (برای اتصال لازم است)" else "Mozilla account (required to connect)",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
                            )
                            if (accounts.isEmpty()) {
                                Text(
                                    text = when {
                                        phaseCode == "no_accounts" && isFa ->
                                            "اکانتی اضافه نشده — موزیلا بدون اکانت فعال وصل نمی‌شود."
                                        phaseCode == "no_accounts" ->
                                            "No account yet — Mozilla cannot connect without one."
                                        isFa -> "در حال خواندن اکانت‌ها از هسته…"
                                        else -> "Reading accounts from the core…"
                                    },
                                    fontSize = 11.sp,
                                    color = AimobixColors.TextSecondary,
                                )
                            }
                            accounts.forEach { acc ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = acc.email,
                                        fontSize = 11.5.sp,
                                        color = if (acc.active) AimobixColors.ConnectedGreen else AimobixColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = when {
                                            acc.active -> if (isFa) "فعال" else "Active"
                                            acc.status == "ready" -> if (isFa) "آماده" else "Ready"
                                            else -> acc.status
                                        },
                                        fontSize = 10.5.sp,
                                        color = if (acc.active) AimobixColors.ConnectedGreen else AimobixColors.AmberGold,
                                        modifier = Modifier.padding(horizontal = 6.dp),
                                    )
                                    Text(
                                        text = if (isFa) "استفاده" else "Use",
                                        fontSize = 10.5.sp,
                                        color = AimobixColors.AmberGold,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color.White.copy(alpha = 0.07f))
                                            .clickable {
                                                scope.launch {
                                                    engine?.activateAccount(ctx, acc.id)
                                                    refreshAccounts()
                                                }
                                            }
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (isFa) "حذف" else "Remove",
                                        fontSize = 10.5.sp,
                                        color = AimobixColors.ErrorRed,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color.White.copy(alpha = 0.07f))
                                            .clickable {
                                                scope.launch {
                                                    engine?.removeAccount(ctx, acc.id)
                                                    refreshAccounts()
                                                }
                                            }
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }

                            if (lastError.isNotBlank()) {
                                Text(text = lastError, fontSize = 10.5.sp, color = AimobixColors.ErrorRed, maxLines = 2)
                            }

                            if (formOpen) {
                                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                    fun fieldBox(): Modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.White.copy(alpha = 0.07f))
                                        .border(0.7.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
                                        .padding(horizontal = 12.dp, vertical = 9.dp)

                                    if (signIn == null) {
                                        BasicTextField(
                                            value = fxEmail,
                                            onValueChange = { fxEmail = it },
                                            singleLine = true,
                                            textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 12.sp),
                                            cursorBrush = SolidColor(AimobixColors.AmberGold),
                                            modifier = fieldBox(),
                                        )
                                        BasicTextField(
                                            value = fxPassword,
                                            onValueChange = { fxPassword = it },
                                            singleLine = true,
                                            textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 12.sp),
                                            cursorBrush = SolidColor(AimobixColors.AmberGold),
                                            modifier = fieldBox(),
                                        )
                                        ActionPill(
                                            label = when {
                                                signInBusy -> if (isFa) "در حال تماس با موزیلا…" else "Contacting Mozilla…"
                                                else -> if (isFa) "شروع ورود" else "Start sign-in"
                                            },
                                            color = AimobixColors.ConnectedGreen,
                                            modifier = Modifier.fillMaxWidth(),
                                            onClick = {
                                                if (signInBusy) return@ActionPill
                                                signInBusy = true
                                                scope.launch {
                                                    lastError = ""
                                                    engine?.signInStart(ctx, fxEmail.trim(), fxPassword)
                                                        ?.onSuccess { signIn = it; answerText = "" }
                                                        ?.onFailure { lastError = it.message.orEmpty() }
                                                    signInBusy = false
                                                }
                                            },
                                        )
                                    } else {
                                        val st = signIn
                                        if (st != null && st.message.isNotBlank()) {
                                            Text(text = st.message, fontSize = 11.sp, color = AimobixColors.TextSecondary, maxLines = 4)
                                        }
                                        if (st != null && st.needsAnswer) {
                                            if (st.captcha.isNotBlank()) {
                                                Text(
                                                    text = if (isFa) "کد/چالش موزیلا:" else "Mozilla challenge:",
                                                    fontSize = 11.sp,
                                                    color = AimobixColors.AmberGold,
                                                )
                                            }
                                            BasicTextField(
                                                value = answerText,
                                                onValueChange = { answerText = it },
                                                singleLine = true,
                                                textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 13.sp),
                                                cursorBrush = SolidColor(AimobixColors.AmberGold),
                                                modifier = fieldBox(),
                                            )
                                            ActionPill(
                                                label = when {
                                                    signInBusy -> if (isFa) "در حال ارسال…" else "Submitting…"
                                                    else -> if (isFa) "ارسال پاسخ" else "Submit answer"
                                                },
                                                color = AimobixColors.AmberGold,
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = {
                                                    if (signInBusy) return@ActionPill
                                                    signInBusy = true
                                                    scope.launch {
                                                        val id = st.id
                                                        engine?.signInAnswer(ctx, id, answerText.trim())
                                                            ?.onSuccess { signIn = it; answerText = "" }
                                                            ?.onFailure { lastError = it.message.orEmpty() }
                                                        signInBusy = false
                                                    }
                                                },
                                            )
                                        }
                                        if (st != null && st.isDone) {
                                            Text(
                                                text = if (isFa) "اکانت با موفق اضافه شد ✓" else "Account added ✓",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = AimobixColors.ConnectedGreen,
                                            )
                                        }
                                        if (st != null && st.isFailed) {
                                            Text(
                                                text = (st.error.ifBlank { st.step }),
                                                fontSize = 11.sp,
                                                color = AimobixColors.ErrorRed,
                                                maxLines = 3,
                                            )
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                            if (st != null && st.isDone) {
                                                ActionPill(
                                                    label = if (isFa) "بستن" else "Close",
                                                    color = AimobixColors.ConnectedGreen,
                                                    modifier = Modifier.weight(1f),
                                                    onClick = {
                                                        formOpen = false
                                                        signIn = null
                                                        fxEmail = ""
                                                        fxPassword = ""
                                                        scope.launch { refreshAccounts() }
                                                    },
                                                )
                                            } else {
                                                ActionPill(
                                                    label = if (isFa) "انصراف" else "Cancel",
                                                    color = AimobixColors.ErrorRed,
                                                    modifier = Modifier.weight(1f),
                                                    onClick = {
                                                        val id = st?.id
                                                        scope.launch {
                                                            if (!id.isNullOrEmpty()) engine?.signInCancel(ctx, id)
                                                            signIn = null
                                                            formOpen = false
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            ActionPill(
                                label = if (isFa) "افزودن اکانت موزیلا" else "Add Mozilla account",
                                color = AimobixColors.AmberGold,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    formOpen = !formOpen
                                    signIn = null
                                    lastError = ""
                                },
                            )
                        }

                        Spacer(modifier = Modifier.height(9.dp))

                        // ---- Relay: network.api_relay (the real "if Mozilla is blocked" knob) ----
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF141826).copy(alpha = 0.90f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                                .padding(13.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (isFa) "ریلی — اگر موزیلا فیلتر شد (Relay)" else "Relay — if Mozilla is blocked",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
                            )
                            MethodToggleCard(
                                title = if (isFa) "فعال‌سازی ریلی" else "Use relay",
                                subtitle = if (isFa) "درخواست‌های کنترلی از ریلی شخصی شما می‌روند؛ ترافیک VPN از آن رد نمی‌شود" else "Control-plane requests go through your own relay; VPN traffic never uses it",
                                checked = relayOn,
                                onCheckedChange = {
                                    relayOn = it
                                    onUpdateMozillaSettings(
                                        mozillaSettings.copy(relayEnabled = it, relayUrl = relayDraft.trim()),
                                    )
                                },
                            )
                            BasicTextField(
                                value = relayDraft,
                                onValueChange = { relayDraft = it },
                                singleLine = true,
                                textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 12.sp),
                                cursorBrush = SolidColor(AimobixColors.AmberGold),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.White.copy(alpha = 0.07f))
                                    .border(0.7.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                            )
                            Text(
                                text = if (isFa) "آدرس https ریلی (target در پارامتر url)" else "Relay https URL (target in the url parameter)",
                                fontSize = 10.sp,
                                color = AimobixColors.TextSecondary,
                            )
                            ActionPill(
                                label = if (isFa) "ذخیره و اعمال ریلی" else "Save relay",
                                color = AimobixColors.ConnectedGreen,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val updated = mozillaSettings.copy(
                                        relayEnabled = relayOn,
                                        relayUrl = relayDraft.trim(),
                                        relayECH = relayEch,
                                        helloSplit = hello,
                                    )
                                    onUpdateMozillaSettings(updated)
                                    Toast.makeText(
                                        ctx,
                                        if (isFa) "ذخیره و اعمال شد ✓" else "Saved and applied ✓",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                },
                            )
                            Text(
                                text = if (isFa) "ECH (پنهان‌کردن نام ریلی)" else "ECH (hide the relay name)",
                                fontSize = 11.sp,
                                color = AimobixColors.TextSecondary,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                listOf("on" to (if (isFa) "روشن" else "On"), "require" to "Require", "off" to (if (isFa) "خاموش" else "Off")).forEach { (v, l) ->
                                    MethodChip(
                                        label = l,
                                        selected = relayEch == v,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            relayEch = v
                                            onUpdateMozillaSettings(mozillaSettings.copy(relayECH = v))
                                        },
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(9.dp))

                        // ---- TLS fragmentation: network.hello_split ----
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF141826).copy(alpha = 0.90f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                                .padding(13.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (isFa) "قطع بخشی از TLS (شکستن فیلتر بر اساس نام دامنه)" else "TLS fragmentation (defeat SNI filtering)",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                listOf(
                                    "auto" to (if (isFa) "خودکار" else "Auto"),
                                    "off" to (if (isFa) "خاموش" else "Off"),
                                    "first-byte" to "1st byte",
                                    "sni" to "SNI",
                                    "record" to "Record",
                                ).forEach { (v, l) ->
                                    MethodChip(
                                        label = l,
                                        selected = hello == v,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            hello = v
                                            onUpdateMozillaSettings(mozillaSettings.copy(helloSplit = v))
                                        },
                                    )
                                }
                            }
                            Text(
                                text = if (isFa) "در شبکه‌هایی که بر اساس نام سرور فیلتر می‌کنند ClientHello را تقسیم می‌کند." else "Splits the TLS ClientHello on networks that filter by server name.",
                                fontSize = 10.sp,
                                color = AimobixColors.TextSecondary,
                            )
                        }
                    } else {
                        Text(
                            text = if (language == AppLanguage.FA) {
                                "این روش کلید خاص خودش را ندارد؛ همهٔ گزینه‌های پشتیبانی‌شده از تنظیمات سراسری برنامه اعمال می‌شوند."
                            } else {
                                "This method has no extra toggles — every supported option is applied from the app's global Settings."
                            },
                            fontSize = 11.sp,
                            color = AimobixColors.TextSecondary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.White.copy(alpha = 0.05f))
                                .padding(12.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MethodToggleCard(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF141826).copy(alpha = 0.90f))
            .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
            .padding(horizontal = 13.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                text = title,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = AimobixColors.TextPrimary,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    fontSize = 10.5.sp,
                    lineHeight = 14.sp,
                    color = AimobixColors.TextSecondary,
                )
            }
        }
        GlassToggleSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun MethodChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) AimobixColors.AmberMid else Color.White.copy(alpha = 0.08f))
            .border(
                width = 0.7.dp,
                color = if (selected) AimobixColors.AmberMid else Color.White.copy(alpha = 0.18f),
                shape = RoundedCornerShape(percent = 50),
            )
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp, horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) Color.Black else AimobixColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CredentialCopyRow(
    label: String,
    value: String,
    maskedByDefault: Boolean = false,
    onCopy: () -> Unit,
) {
    var revealed by remember(value, maskedByDefault) { mutableStateOf(!maskedByDefault) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, fontSize = 9.5.sp, color = AimobixColors.TextSecondary)
            Text(
                text = if (revealed) value else "••••••••••••",
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = AimobixColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (maskedByDefault) {
            Text(
                text = if (revealed) "🙈" else "👁",
                fontSize = 13.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { revealed = !revealed }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
        Text(
            text = "⧉",
            fontSize = 14.sp,
            color = AimobixColors.AmberGold,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onCopy)
                .padding(horizontal = 4.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun ActionPill(
    label: String,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(color.copy(alpha = 0.16f))
            .border(0.8.dp, color.copy(alpha = 0.44f), RoundedCornerShape(percent = 50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun copySensitive(ctx: Context, label: String, secret: String, toastText: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText(label, secret)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    cm.setPrimaryClip(clip)
    Toast.makeText(ctx, toastText, Toast.LENGTH_SHORT).show()
}

