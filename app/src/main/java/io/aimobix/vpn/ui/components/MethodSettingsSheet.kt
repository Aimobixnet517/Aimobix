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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.ProtonEngine
import io.aimobix.vpn.engine.ProtonUiState
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ProtonSettings
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.launch

/**
 * Dedicated per-method settings sheet opened from HomeScreen.
 * NOTE: Global **Split Tunnel (Apps)** was moved to app-wide Settings (`SettingsScreen`)
 * so every method shares one unified Split Tunnel policy automatically.
 *
 *  - Lantern: Smart Routing (`.ir` domain bypass)
 *  - Proton VPN: NetShield level, Moderate NAT, VPN Accelerator, Persistent Keepalive,
 *    Free-only / Hide high-load filters, Re-login, Import `.conf`, Sign out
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
    copy: AimobixCopy,
    onToggleSmartRouting: (Boolean) -> Unit,
    onUpdateProtonSettings: (ProtonSettings) -> Unit,
    onOpenProtonAuth: () -> Unit,
    onImportProtonConfig: () -> Unit,
    onLogoutProton: () -> Unit,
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
                    if (!isProton) {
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
                    } else {
                        // Proton-specific Method Settings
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
                                    0 to (if (language == AppLanguage.FA) "خاموش" else "Off"),
                                    1 to (if (language == AppLanguage.FA) "بدافزار" else "Malware"),
                                    2 to (if (language == AppLanguage.FA) "تبلیغ+بدافزار" else "Ads+Malware"),
                                ).forEach { (lvl, label) ->
                                    MethodChip(
                                        label = label,
                                        selected = protonSettings.netShieldLevel == lvl,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onUpdateProtonSettings(protonSettings.copy(netShieldLevel = lvl)) },
                                    )
                                }
                            }
                        }

                        MethodToggleCard(
                            title = copy.protonModerateNat,
                            subtitle = copy.protonModerateNatDesc,
                            checked = protonSettings.moderateNat,
                            onCheckedChange = { onUpdateProtonSettings(protonSettings.copy(moderateNat = it)) },
                        )

                        MethodToggleCard(
                            title = copy.protonAccelerator,
                            subtitle = copy.protonAcceleratorDesc,
                            checked = protonSettings.vpnAccelerator,
                            onCheckedChange = { onUpdateProtonSettings(protonSettings.copy(vpnAccelerator = it)) },
                        )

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
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(0 to "Off", 15 to "15s", 25 to "25s").forEach { (sec, label) ->
                                    MethodChip(
                                        label = label,
                                        selected = protonSettings.persistentKeepaliveSec == sec,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onUpdateProtonSettings(protonSettings.copy(persistentKeepaliveSec = sec)) },
                                    )
                                }
                            }
                        }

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

                        // OpenVPN UDP/TCP credentials card (sensitive clipboard + connect-first guard)
                        val ctx = LocalContext.current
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

