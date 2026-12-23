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
import io.aimobix.vpn.engine.AutoEngine
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.aether.AetherEngine
import io.aimobix.vpn.engine.aether.EchTest
import io.aimobix.vpn.engine.lantern.LanternEngine
import io.aimobix.vpn.engine.proton.ProtonEngine
import io.aimobix.vpn.engine.proton.ProtonUiState
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.AetherSettings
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
    aetherSettings: AetherSettings = AetherSettings(),
    onUpdateAetherSettings: (AetherSettings) -> Unit = {},
    onTorSettingsChanged: () -> Unit = {},
    onTorReconnect: () -> Unit = {},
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
                    if (activeMethod.id == "tor") {
                        TorSettingsPanel(language = language, onChanged = onTorSettingsChanged, onReconnect = onTorReconnect)
                    } else if (activeMethod.id == LanternEngine.ID) {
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
                        // Persist edits locally; apply the complete selection on next connect.
                        val isFa = language == AppLanguage.FA
                        val ctx = LocalContext.current
                        var relayOn by remember { mutableStateOf(mozillaSettings.relayEnabled) }
                        var relayEch by remember { mutableStateOf(mozillaSettings.relayECH) }
                        var hello by remember { mutableStateOf(mozillaSettings.helloSplit) }
                        var relayDraft by remember { mutableStateOf(mozillaSettings.relayUrl) }
                        var transport by remember { mutableStateOf(mozillaSettings.transport) }
                        var ipVersion by remember { mutableStateOf(mozillaSettings.ipVersion) }

                        fun saveAll(showToast: Boolean = true) {
                            onUpdateMozillaSettings(
                                mozillaSettings.copy(
                                    relayEnabled = relayOn,
                                    relayUrl = relayDraft.trim(),
                                    relayECH = relayEch,
                                    helloSplit = hello,
                                    transport = transport,
                                    ipVersion = ipVersion,
                                ),
                            )
                            if (showToast) {
                                Toast.makeText(
                                    ctx,
                                    if (isFa) "ذخیره شد؛ در اتصال بعدی اعمال می‌شود" else "Saved; applies on next connection",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }

                        fun cardMod(): Modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0xFF141826).copy(alpha = 0.90f))
                            .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                            .padding(13.dp)

                        // ---- Relay: network.api_relay (the real "if Mozilla is blocked") ----
                        Column(modifier = cardMod(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = if (isFa) "\u0631\u06cc\u0644\u06cc \u2014 \u0627\u06af\u0631 \u0645\u0648\u0632\u06cc\u0644\u0627 \u0641\u06cc\u0644\u062a\u0631 \u0634\u062f (Relay)" else "Relay \u2014 if Mozilla is blocked",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
                            )
                            MethodToggleCard(
                                title = if (isFa) "\u0641\u0639\u0627\u0644\u0633\u0627\u0632\u06cc \u0631\u06cc\u0644\u06cc" else "Use relay",
                                subtitle = if (isFa) "\u062f\u0631\u062e\u0648\u0627\u0633\u062a\u200c\u0647\u0627\u06cc \u06a9\u0646\u062a\u0631\u0644\u06cc \u0627\u0632 \u0631\u06cc\u0644\u06cc \u0634\u062e\u0635\u06cc \u0634\u0645\u0627 \u0645\u06cc\u200c\u0631\u0648\u0646\u062f\u061b \u062a\u0631\u0627\u0641\u06cc\u06a9 VPN \u0627\u0632 \u0622\u0646 \u0631\u062f \u0646\u0645\u06cc\u200c\u0634\u0648\u062f" else "Control-plane requests go through your own relay; VPN traffic never uses it",
                                checked = relayOn,
                                onCheckedChange = {
                                    relayOn = it
                                    saveAll()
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
                                text = if (isFa) "\u0622\u062f\u0631\u0633 https \u0631\u06cc\u0644\u06cc (target \u062f\u0631 \u067e\u0627\u0631\u0627\u0645\u062a\u0631 url)" else "Relay https URL (target in the url parameter)",
                                fontSize = 10.sp,
                                color = AimobixColors.TextSecondary,
                            )
                            ActionPill(
                                label = if (isFa) "\u0630\u062e\u06cc\u0631\u0647 \u0648 \u0627\u0639\u0645\u0627\u0644 \u0631\u06cc\u0644\u06cc" else "Save relay",
                                color = AimobixColors.ConnectedGreen,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { saveAll() },
                            )
                            Text(
                                text = if (isFa) "ECH \u067e\u0646\u0647\u0627\u0646\u200c\u06a9\u0631\u062f\u0646 \u0646\u0627\u0645 \u0631\u06cc\u0644\u06cc" else "ECH (hide the relay name)",
                                fontSize = 11.sp,
                                color = AimobixColors.TextSecondary,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                listOf(
                                    "on" to (if (isFa) "\u0631\u0648\u0634\u0646" else "On"),
                                    "require" to "Require",
                                    "off" to (if (isFa) "\u062e\u0627\u0645\u0648\u0634" else "Off"),
                                ).forEach { (v, l) ->
                                    MethodChip(
                                        label = l,
                                        selected = relayEch == v,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            relayEch = v
                                            saveAll()
                                        },
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(9.dp))

                        // ---- TLS fragmentation: network.hello_split ----
                        Column(modifier = cardMod(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = if (isFa) "\u0642\u0637\u0639 \u0628\u062e\u0634\u06cc \u0627\u0632 TLS \u0628\u0631\u0627\u06cc \u0634\u06a9\u0633\u062a\u0646 \u0641\u06cc\u0644\u062a\u0631 \u0628\u0631 \u0627\u0633\u0645 \u062f\u0627\u0645\u0646\u0647" else "TLS fragmentation (defeat SNI filtering)",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                listOf(
                                    "auto" to (if (isFa) "\u062e\u0648\u062f\u06a9\u0627\u0631" else "Auto"),
                                    "off" to (if (isFa) "\u062e\u0627\u0645\u0648\u0634" else "Off"),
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
                                            saveAll()
                                        },
                                    )
                                }
                            }
                            Text(
                                text = if (isFa) "\u062f\u0631 \u0634\u0628\u06a9\u0647\u200c\u0647\u0627\u06cc \u06a9\u0647 \u0628\u0631 \u0627\u0633\u0645 \u0646\u0627\u0645 \u0633\u0631\u0648\u0631 \u0641\u06cc\u0644\u062a\u0631 \u0645\u06cc\u200c\u06a9\u0646\u0646\u062f ClientHello \u0631\u0627 \u062a\u0642\u0633\u06cc\u0645 \u0645\u06cc\u200c\u06a9\u0646\u062f." else "Splits the TLS ClientHello on networks that filter by server name.",
                                fontSize = 10.sp,
                                color = AimobixColors.TextSecondary,
                            )
                        }

                        Spacer(modifier = Modifier.height(9.dp))

                        // ---- Transport (h1/h2/h3 — h3 is QUIC): proxy.transport ----
                        Column(modifier = cardMod(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = if (isFa) "\u0648\u0636\u0639\u06cc\u062a \u0627\u0631\u062a\u0628\u0627\u0637 \u0628\u0627 \u0645\u0648\u0632\u06cc\u0644\u0627" else "Transport to Mozilla",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                listOf(
                                    "auto" to (if (isFa) "پیش‌فرض (HTTP/2)" else "Default (HTTP/2)"),
                                    "h1" to "HTTP/1",
                                    "h2" to "HTTP/2",
                                    "h3" to "HTTP/3",
                                ).forEach { (v, l) ->
                                    MethodChip(
                                        label = l,
                                        selected = transport == v,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            transport = v
                                            saveAll()
                                        },
                                    )
                                }
                            }
                            Text(
                                text = if (isFa) "HTTP/3 \u062f\u0631 \u0645\u0634\u0627\u0628\u0647\u200c\u0647\u0627\u06cc \u06a9\u0647 QUIC \u0631\u0627 \u0641\u06cc\u0644\u062a\u0631 \u0645\u06cc\u200c\u06a9\u0646\u0646\u062f \u0631\u0627 \u0633\u0631\u06cc\u0639\u200c\u062a\u0631 \u0645\u06cc\u200c\u062f\u0647\u062f." else "HTTP/3 uses QUIC and survives networks that throttle TCP.",
                                fontSize = 10.sp,
                                color = AimobixColors.TextSecondary,
                            )
                        }

                        Spacer(modifier = Modifier.height(9.dp))

                        // ---- IP strategy: proxy.ip_version ----
                        Column(modifier = cardMod(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = if (isFa) "\u0631\u0648\u0634 \u0627\u0639\u062f\u0627\u062f \u0627\u0631\u062a\u0628\u0627\u0637 (IPv4/IPv6)" else "IP strategy (IPv4/IPv6)",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                listOf(
                                    "auto" to (if (isFa) "\u062e\u0648\u062f\u06a9\u0627\u0631" else "Auto"),
                                    "dual" to "Dual",
                                    "ipv6_first" to "IPv6 first",
                                    "ipv4" to "IPv4",
                                    "ipv6" to "IPv6",
                                ).forEach { (v, l) ->
                                    MethodChip(
                                        label = l,
                                        selected = ipVersion == v,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            ipVersion = v
                                            saveAll()
                                        },
                                    )
                                }
                            }
                            Text(
                                text = if (isFa) "IPv6 first \u062f\u0631 \u0634\u0628\u06a9\u0647\u200c\u0647\u0627\u06cc \u06a9\u0647 IPv6 \u0631\u0627 \u0641\u06cc\u0644\u062a\u0631 \u0645\u06cc\u200c\u06a9\u0646\u0646\u062f \u0645\u0648\u062c\u0648\u062f \u0627\u0633\u062a." else "IPv6 first prefers lines where IPv6 actually works.",
                                fontSize = 10.sp,
                                color = AimobixColors.TextSecondary,
                            )
                        }
                    } else if (activeMethod.id == AetherEngine.ID || activeMethod.id == AutoEngine.ID) {
                        // Every toggle maps 1:1 onto an engine flag (see AetherArgs);
                        // saved locally, applied on the next connect.
                        val isFa = language == AppLanguage.FA
                        val ctx = LocalContext.current
                        var protocol by remember { mutableStateOf(aetherSettings.protocol) }
                        var scan by remember { mutableStateOf(aetherSettings.scanMode) }
                        var ipVer by remember { mutableStateOf(aetherSettings.ipVersion) }
                        var noize by remember { mutableStateOf(aetherSettings.noize) }
                        var fragment by remember { mutableStateOf(aetherSettings.fragment) }
                        // ECH ships as a three-way choice with Off recommended: a bare
                        // toggle is too easy to flip by accident, and ECH cuts the
                        // connection on networks that cannot fetch its keys.
                        var echMode by remember {
                            mutableStateOf(
                                when {
                                    !aetherSettings.ech -> "off"
                                    aetherSettings.echDomain.isBlank() -> "auto"
                                    else -> "domain"
                                },
                            )
                        }
                        var echDomainDraft by remember { mutableStateOf(aetherSettings.echDomain) }
                        var echDnsDraft by remember { mutableStateOf(aetherSettings.echDns) }
                        var echTesting by remember { mutableStateOf(false) }
                        var echTestResults by remember { mutableStateOf(emptyList<Pair<String, EchTest.Result>>()) }
                        var quick by remember { mutableStateOf(aetherSettings.quickReconnect) }


                        fun saveAether(showToast: Boolean = false) {
                            onUpdateAetherSettings(
                                aetherSettings.copy(
                                    protocol = protocol,
                                    scanMode = scan,
                                    ipVersion = ipVer,
                                    noize = noize,
                                    fragment = fragment,
                                    ech = echMode != "off",
                                    echDomain = if (echMode == "domain") echDomainDraft.trim() else "",
                                    quickReconnect = quick,
                                    echDns = if (echMode == "off") "" else echDnsDraft.trim(),
                                ),
                            )
                            if (showToast) {
                                Toast.makeText(
                                    ctx,
                                    if (isFa) "ذخیره شد؛ در اتصال بعدی اعمال می‌شود" else "Saved; applies on next connection",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }

                        fun cardMod(): Modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0xFF141826).copy(alpha = 0.90f))
                            .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                            .padding(13.dp)

                        @Composable
                        fun chipRow(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                options.forEach { (v, l) ->
                                    MethodChip(
                                        label = l,
                                        selected = selected == v,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            onSelect(v)
                                            saveAether()
                                        },
                                    )
                                }
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = cardMod(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = if (isFa) "پروتکل اتصال" else "Protocol",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AimobixColors.AmberGold,
                                )
                                chipRow(
                                    listOf(
                                        "auto" to (if (isFa) "خودکار" else "Auto"),
                                        "masque" to "MASQUE",
                                        "wg" to "WireGuard",
                                        "gool" to "gool",
                                        "mim" to "mim",
                                    ),
                                    protocol,
                                ) { protocol = it }
                                Text(
                                    text = if (isFa) {
                                        "خودکار: MASQUE → MASQUE روی HTTP/2 → WireGuard → gool؛ هر مرحله تا وصل‌شدن واقعی تونل امتحان می‌شود."
                                    } else {
                                        "Auto walks MASQUE → MASQUE over HTTP/2 → WireGuard → gool until one tunnel really serves."
                                    },
                                    fontSize = 10.sp,
                                    color = AimobixColors.TextSecondary,
                                )
                            }

                            Column(modifier = cardMod(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = if (isFa) "حالت اسکن گیت‌وی" else "Gateway scan mode",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AimobixColors.AmberGold,
                                )
                                chipRow(
                                    listOf(
                                        "turbo" to (if (isFa) "سریع" else "Turbo"),
                                        "balanced" to (if (isFa) "متعادل" else "Balanced"),
                                        "thorough" to (if (isFa) "کامل" else "Thorough"),
                                        "verified" to (if (isFa) "تأییدشده" else "Verified"),
                                        "ironclad" to "Ironclad",
                                    ),
                                    scan,
                                ) { scan = it }
                            }

                            Column(modifier = cardMod(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = if (isFa) "نسخهٔ IP" else "IP version",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AimobixColors.AmberGold,
                                )
                                chipRow(
                                    listOf(
                                        "4" to "IPv4",
                                        "6" to "IPv6",
                                        "dual" to (if (isFa) "دوگانه" else "Dual"),
                                    ),
                                    ipVer,
                                ) { ipVer = it }
                                Text(
                                    text = if (isFa) "ضد DPI (Noize)" else "Anti-DPI (Noize)",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AimobixColors.AmberGold,
                                )
                                chipRow(
                                    listOf(
                                        "off" to (if (isFa) "خاموش" else "Off"),
                                        "light" to (if (isFa) "سبک" else "Light"),
                                        "firewall" to "Firewall",
                                        "balanced" to (if (isFa) "متعادل" else "Balanced"),
                                        "gfw" to "GFW",
                                        "aggressive" to (if (isFa) "تهاجمی" else "Aggressive"),
                                    ),
                                    noize,
                                ) { noize = it }
                            }

                            Column(modifier = cardMod(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MethodToggleCard(
                                    title = if (isFa) "تقسیم ClientHello (fragment)" else "ClientHello fragmentation",
                                    subtitle = if (isFa) {
                                        "برای شبکه‌هایی که کل Hello را می‌برند؛ روی ایران معمولاً لازم است."
                                    } else {
                                        "For networks that cut a whole ClientHello; usually needed in Iran."
                                    },
                                    checked = fragment,
                                    onCheckedChange = {
                                        fragment = it
                                        saveAether()
                                    },
                                )
                                Text(
                                    text = "ECH",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AimobixColors.AmberGold,
                                )
                                chipRow(
                                    listOf(
                                        "off" to (if (isFa) "خاموش" else "Off"),
                                        "auto" to (if (isFa) "خودکار" else "Auto"),
                                        "domain" to (if (isFa) "دامنه" else "Domain"),
                                    ),
                                    echMode,
                                ) { mode ->
                                    echMode = mode
                                    if (mode != "domain") echDomainDraft = ""
                                    saveAether()
                                }
                                if (echMode == "domain") {
                                    BasicTextField(
                                        value = echDomainDraft,
                                        onValueChange = {
                                            echDomainDraft = it
                                            saveAether()
                                        },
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
                                }
                                if (echMode != "off") {
                                    // Resolver the engine asks for the key: the udp://1.1.1.1
                                    // default is blocked on Iranian networks — presets below
                                    // carry reachable DoH endpoints, each with a live test.
                                    BasicTextField(
                                        value = echDnsDraft,
                                        onValueChange = {
                                            echDnsDraft = it
                                            saveAether()
                                        },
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
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        EchTest.PRESETS.forEach { (label, domain, dns) ->
                                            MethodChip(
                                                label = label,
                                                selected = echMode == "domain" && echDomainDraft == domain && echDnsDraft == dns,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    echMode = "domain"
                                                    echDomainDraft = domain
                                                    echDnsDraft = dns
                                                    saveAether()
                                                },
                                            )
                                        }
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        MethodChip(
                                            label = when {
                                                echTesting -> if (isFa) "در حال آزمون…" else "Testing…"
                                                else -> if (isFa) "آزمون ECH" else "Test ECH"
                                            },
                                            selected = false,
                                            onClick = {
                                                if (!echTesting) {
                                                    echTesting = true
                                                    echTestResults = emptyList()
                                                    scope.launch {
                                                        echTestResults = EchTest.PRESETS.map { (label, domain, dns) ->
                                                            label to EchTest.test(domain, dns)
                                                        }
                                                        echTesting = false
                                                    }
                                                }
                                            },
                                        )
                                    }
                                    echTestResults.forEach { (label, r) ->
                                        Text(
                                            text = (if (r.ok) "✓ " else "✗ ") + label + " · " +
                                                (if (r.ok) "${r.ms}ms" else r.detail.take(38)),
                                            fontSize = 10.sp,
                                            color = if (r.ok) AimobixColors.ConnectedGreen else AimobixColors.TextSecondary,
                                        )
                                    }
                                }
                                Text(
                                    text = if (isFa) {
                                        "پیشنهادی: خاموش. اگر روشن کردید: رزلور پیش‌فرض موتور (۱٫۱٫۱٫۱) در ایران مسدود است و کلید ECH نمی‌رسد؛ " +
                                            "پیشنهادهای بالا رزلورهای DoH جایگزین‌اند و دکمهٔ «آزمون ECH» همین الان رزلور را امتحان می‌کند."
                                    } else {
                                        "Recommended: Off. If you enable it: the engine's default resolver (1.1.1.1) is blocked in " +
                                            "Iran so the ECH key never arrives; the presets above ship reachable DoH resolvers and " +
                                            "\"Test ECH\" checks the resolver right now."
                                    },
                                    fontSize = 10.sp,
                                    color = AimobixColors.TextSecondary,
                                )
                                MethodToggleCard(
                                    title = if (isFa) "اتصال سریع دوباره" else "Quick reconnect",
                                    subtitle = if (isFa) "از آخرین گیت‌وی سالم دوباره استفاده می‌کند" else "Re-uses the last working gateway instead of rescanning",
                                    checked = quick,
                                    onCheckedChange = {
                                        quick = it
                                        saveAether()
                                    },
                                )
                            }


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
internal fun ActionPill(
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

