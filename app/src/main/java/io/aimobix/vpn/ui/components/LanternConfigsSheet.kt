package io.aimobix.vpn.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.LanternServers
import io.aimobix.vpn.engine.ProtonProtocol
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.ServerLocationGroup
import io.aimobix.vpn.model.ServerProbeStatus
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.launch

/**
 * High-opacity frosted liquid-glass configs sheet serving BOTH Lantern AND Proton VPN:
 *  - In **Lantern** mode: groups locations by Country/City with expandable endpoints + manual Update.
 *  - In **Proton** mode: shows EVERY config across ALL countries with color-coded protocol badges
 *    right beside each config (`WireGuard`, `OpenVPN UDP`, `OpenVPN TCP`), live protocol filter chips,
 *    search box, **Test All**, AND a **per-config `Test` button** beside every single entry!
 */
@Composable
fun LanternConfigsSheet(
    visible: Boolean,
    configs: List<ServerConfigItem>,
    selectedTag: String,
    isTesting: Boolean,
    testingTags: Set<String> = emptySet(),
    copy: AimobixCopy,
    isProtonMode: Boolean = false,
    onSelectConfig: (String) -> Unit,
    onManualUpdate: () -> Unit,
    onTestAll: (() -> Unit)? = null,
    onTestSingle: ((String) -> Unit)? = null,
    onExportOvpn: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dragOffsetY = remember { Animatable(0f) }
    val dismissThresholdPx = with(density) { 100.dp.toPx() }
    val expandedLocations = remember { mutableStateMapOf<String, Boolean>() }

    var searchQuery by remember { mutableStateOf("") }
    var protoFilter by remember { mutableStateOf("all") } // all | wireguard | openvpn_udp | openvpn_tcp

    if (visible) {
        BackHandler { onDismiss() }
    }

    LaunchedEffect(visible) {
        if (visible) dragOffsetY.snapTo(0f)
    }

    // Lantern grouped view
    val allGroups = remember(configs, isProtonMode) {
        if (isProtonMode) emptyList() else LanternServers.groupByLocation(configs)
    }
    val lanternGroups = remember(allGroups) { allGroups.filter { it.isLanternGroup } }
    val nonLanternNodes = remember(allGroups) {
        allGroups.filterNot { it.isLanternGroup }.flatMap { it.servers }
    }

    // Proton filtered flat list (every country & every protocol clearly visible!)
    val wgCount = remember(configs, isProtonMode) { if (isProtonMode) configs.count { it.protocolKind == ProtonProtocol.WIREGUARD.key } else 0 }
    val udpCount = remember(configs, isProtonMode) { if (isProtonMode) configs.count { it.protocolKind == ProtonProtocol.OPENVPN_UDP.key } else 0 }
    val tcpCount = remember(configs, isProtonMode) { if (isProtonMode) configs.count { it.protocolKind == ProtonProtocol.OPENVPN_TCP.key } else 0 }
    val protonFiltered = remember(configs, isProtonMode, protoFilter, searchQuery) {
        if (!isProtonMode) return@remember emptyList()
        val q = searchQuery.trim().lowercase()
        configs.filter { item ->
            val protoOk = protoFilter == "all" || item.protocolKind == protoFilter
            val searchOk = q.isEmpty() ||
                item.country.lowercase().contains(q) ||
                item.countryCode.lowercase().contains(q) ||
                item.city.lowercase().contains(q) ||
                item.tag.lowercase().contains(q) ||
                item.serverHost.lowercase().contains(q) ||
                item.protocolBadge.lowercase().contains(q)
            protoOk && searchOk
        }
    }

    val infinite = rememberInfiniteTransition(label = "configsTestAnim")
    val spin by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(950, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "updateSpin",
    )
    val shimmerX by infinite.animateFloat(
        initialValue = -1f,
        targetValue = 2f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmerProgress",
    )
    val pulseAlpha by infinite.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(650, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "testingDotPulse",
    )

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
                .padding(start = 10.dp, end = 10.dp, bottom = 102.dp, top = 58.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 620.dp)
                    .graphicsLayer { translationY = dragOffsetY.value.coerceAtLeast(0f) }
                    .glassSurface(
                        shape = RoundedCornerShape(30.dp),
                        topAlpha = 0.14f,
                        bottomAlpha = 0.05f,
                        borderTopAlpha = 0.40f,
                        borderBottomAlpha = 0.12f,
                        accentTint = AimobixColors.ConnectedGreen,
                        borderWidth = 1.05.dp,
                        tintColor = Color(0xFF0C0F1A),
                        tintAlpha = 0.96f,
                    )
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragEnd = {
                                scope.launch {
                                    if (dragOffsetY.value > dismissThresholdPx) {
                                        onDismiss()
                                    } else {
                                        dragOffsetY.animateTo(
                                            0f,
                                            animationSpec = spring(dampingRatio = 0.70f, stiffness = Spring.StiffnessMedium),
                                        )
                                    }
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
                    .padding(horizontal = 14.dp, vertical = 14.dp),
            ) {
                // Drag handle
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 10.dp)
                        .width(42.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.34f)),
                )

                // Header with Test All & Update buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        ConfigsGlassBadge(size = 32.dp, isActive = isTesting || configs.any { it.delayMs > 0 })
                        Column {
                            Text(
                                text = if (isProtonMode) copy.protonConfigsTitle else copy.configsSheetTitle,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = AimobixColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = when {
                                    isTesting -> copy.configsTesting
                                    isProtonMode -> "WireGuard • OpenVPN UDP • OpenVPN TCP"
                                    else -> "${lanternGroups.size} • ${configs.size} ${copy.configsEndpointsLabel}"
                                },
                                fontSize = 10.sp,
                                color = if (isTesting) AimobixColors.AmberGold else AimobixColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (isProtonMode && onTestAll != null) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(AimobixColors.ConnectedGreen.copy(alpha = 0.18f))
                                    .border(0.7.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.50f), RoundedCornerShape(percent = 50))
                                    .clickable(enabled = !isTesting && configs.isNotEmpty()) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onTestAll()
                                    }
                                    .padding(horizontal = 9.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (isTesting) {
                                    CircularProgressIndicator(
                                        color = AimobixColors.ConnectedGreen,
                                        strokeWidth = 1.6.dp,
                                        modifier = Modifier.size(11.dp),
                                    )
                                }
                                Text(
                                    text = if (isTesting) copy.testingLabel else copy.protonTestAll,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = AimobixColors.ConnectedGreen,
                                )
                            }
                        }

                        Row(
                            modifier = Modifier
                                .glassSurface(
                                    shape = RoundedCornerShape(percent = 50),
                                    topAlpha = 0.16f,
                                    bottomAlpha = 0.05f,
                                    borderTopAlpha = 0.40f,
                                    accentTint = AimobixColors.AmberGold,
                                    tintColor = Color(0xFF1D1827),
                                    tintAlpha = 0.90f,
                                )
                                .clickable(enabled = !isTesting) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onManualUpdate()
                                }
                                .padding(horizontal = 9.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(modifier = Modifier.graphicsLayer { rotationZ = if (isTesting) spin else 0f }) {
                                RefreshGlassGlyph(tint = AimobixColors.AmberGold, size = 13.dp)
                            }
                            if (!isProtonMode) {
                                Text(
                                    text = if (isTesting) copy.updatingLabel else copy.updateLabel,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AimobixColors.AmberGold,
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .size(30.dp)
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
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }

                if (isTesting) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color.White.copy(alpha = 0.08f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer { translationX = shimmerX * size.width * 0.45f }
                                .background(
                                    Brush.horizontalGradient(
                                        colors = listOf(
                                            Color.Transparent,
                                            AimobixColors.AmberGold.copy(alpha = 0.90f),
                                            AimobixColors.ConnectedGreen.copy(alpha = 0.80f),
                                            Color.Transparent,
                                        )
                                    )
                                ),
                        )
                    }
                }

                if (isProtonMode) {
                    Spacer(modifier = Modifier.height(8.dp))
                    // Search bar
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.07f))
                            .border(0.7.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = copy.protonSearchHint,
                                fontSize = 11.5.sp,
                                color = AimobixColors.TextSecondary.copy(alpha = 0.72f),
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 12.sp),
                            cursorBrush = SolidColor(AimobixColors.AmberGold),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Spacer(modifier = Modifier.height(7.dp))
                    // Protocol filter chips: All | WireGuard | OpenVPN UDP | OpenVPN TCP
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ProtocolFilterChip(
                            label = copy.protonFilterAll,
                            selected = protoFilter == "all",
                            accent = AimobixColors.AmberGold,
                            onClick = { protoFilter = "all" },
                        )
                        ProtocolFilterChip(
                            label = "WireGuard",
                            selected = protoFilter == ProtonProtocol.WIREGUARD.key,
                            accent = AimobixColors.ConnectedGreen,
                            onClick = { protoFilter = ProtonProtocol.WIREGUARD.key },
                        )
                        ProtocolFilterChip(
                            label = "OpenVPN UDP",
                            selected = protoFilter == ProtonProtocol.OPENVPN_UDP.key,
                            accent = Color(0xFFFBBF24),
                            onClick = { protoFilter = ProtonProtocol.OPENVPN_UDP.key },
                        )
                        ProtocolFilterChip(
                            label = "OpenVPN TCP",
                            selected = protoFilter == ProtonProtocol.OPENVPN_TCP.key,
                            accent = Color(0xFFA78BFA),
                            onClick = { protoFilter = ProtonProtocol.OPENVPN_TCP.key },
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = copy.configsUpdateHint,
                        fontSize = 10.5.sp,
                        color = AimobixColors.TextSecondary.copy(alpha = 0.86f),
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                val isAutoSelected = selectedTag.isBlank() || selectedTag == LanternServers.AUTO_TAG
                ServerConfigRow(
                    flag = "✨",
                    title = copy.configsAutoTitle,
                    subtitle = if (isProtonMode) "Best WireGuard server" else copy.configsAutoDesc,
                    protocolBadge = if (isProtonMode) "WireGuard" else "",
                    protocolKind = if (isProtonMode) ProtonProtocol.WIREGUARD.key else "",
                    status = if (isTesting) ServerProbeStatus.TESTING else ServerProbeStatus.ONLINE_FAST,
                    delayMs = 0,
                    selected = isAutoSelected,
                    pulseAlpha = pulseAlpha,
                    copy = copy,
                    isAutoRow = true,
                    nodeCount = 0,
                    expanded = false,
                    onToggleExpand = null,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectConfig(LanternServers.AUTO_TAG)
                    },
                )

                Spacer(modifier = Modifier.height(8.dp))

                if (isProtonMode) {
                    if (protonFiltered.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 26.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (isTesting) copy.configsTesting else copy.protonConfigsEmpty,
                                fontSize = 12.sp,
                                color = AimobixColors.TextSecondary,
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            items(protonFiltered, key = { "prt_${it.tag}" }) { node ->
                                // Strictly: Flag icon + Country name + Protocol badge — ZERO numbers!
                                val cleanCountry = node.country
                                    .replace(Regex("[0-9#]+"), "")
                                    .trim()
                                    .ifBlank { node.countryCode.ifBlank { "Proton" } }
                                val rowTesting = isTesting || node.isTesting || node.tag in testingTags

                                ServerConfigRow(
                                    flag = LanternServers.countryFlag(node.countryCode),
                                    title = cleanCountry,
                                    subtitle = "",
                                    protocolBadge = node.protocolBadge,
                                    protocolKind = node.protocolKind,
                                    status = if (rowTesting) ServerProbeStatus.TESTING else node.status,
                                    delayMs = node.delayMs,
                                    selected = !isAutoSelected && node.tag == selectedTag,
                                    pulseAlpha = pulseAlpha,
                                    copy = copy,
                                    isAutoRow = false,
                                    isProtonRow = true,
                                    nodeCount = 0,
                                    expanded = false,
                                    onToggleExpand = null,
                                    onTestSingle = if (onTestSingle != null) ({ onTestSingle(node.tag) }) else null,
                                    isSingleTesting = rowTesting,
                                    onExportOvpn = if (node.canExportOvpn && onExportOvpn != null) ({ onExportOvpn(node.tag) }) else null,
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        if (node.isConnectableInApp) {
                                            onSelectConfig(node.tag)
                                        } else if (onExportOvpn != null) {
                                            onExportOvpn(node.tag)
                                        }
                                    },
                                )
                            }
                        }
                    }
                } else {
                    if (lanternGroups.isEmpty() && nonLanternNodes.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 28.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (isTesting) copy.configsTesting else copy.configsEmpty,
                                fontSize = 12.5.sp,
                                color = AimobixColors.TextSecondary,
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(lanternGroups, key = { "loc_${it.key}" }) { group ->
                                LocationGroupItem(
                                    group = group,
                                    selectedTag = selectedTag,
                                    isAutoSelected = isAutoSelected,
                                    expanded = expandedLocations[group.key] == true,
                                    pulseAlpha = pulseAlpha,
                                    copy = copy,
                                    onToggleExpand = {
                                        expandedLocations[group.key] = !(expandedLocations[group.key] ?: false)
                                    },
                                    onSelectTag = { tag ->
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelectConfig(tag)
                                    },
                                )
                            }

                            if (nonLanternNodes.isNotEmpty()) {
                                item(key = "other_header") {
                                    Text(
                                        text = "${copy.configsOtherSection} (${nonLanternNodes.size})",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = AimobixColors.AmberGold.copy(alpha = 0.88f),
                                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp, start = 4.dp),
                                    )
                                }
                                items(nonLanternNodes, key = { "other_${it.tag}" }) { node ->
                                    val title = when {
                                        node.city.isNotBlank() && node.country.isNotBlank() -> "${node.city}, ${node.country}"
                                        node.country.isNotBlank() -> node.country
                                        node.city.isNotBlank() -> node.city
                                        else -> node.tag
                                    }
                                    val sub = listOfNotNull(
                                        node.type.takeIf { it.isNotBlank() }?.uppercase(),
                                        node.serverHost.takeIf { it.isNotBlank() },
                                    ).joinToString(" • ").ifBlank { node.tag }
                                    ServerConfigRow(
                                        flag = LanternServers.countryFlag(node.countryCode),
                                        title = title,
                                        subtitle = sub,
                                        protocolBadge = "",
                                        protocolKind = "",
                                        status = node.status,
                                        delayMs = node.delayMs,
                                        selected = !isAutoSelected && node.tag == selectedTag,
                                        pulseAlpha = pulseAlpha,
                                        copy = copy,
                                        isAutoRow = false,
                                        nodeCount = 0,
                                        expanded = false,
                                        onToggleExpand = null,
                                        onClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onSelectConfig(node.tag)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProtocolFilterChip(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 10.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        color = if (selected) Color.Black else accent,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) accent else accent.copy(alpha = 0.14f))
            .border(0.7.dp, accent.copy(alpha = if (selected) 0.9f else 0.38f), RoundedCornerShape(percent = 50))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
    )
}

@Composable
private fun LocationGroupItem(
    group: ServerLocationGroup,
    selectedTag: String,
    isAutoSelected: Boolean,
    expanded: Boolean,
    pulseAlpha: Float,
    copy: AimobixCopy,
    onToggleExpand: () -> Unit,
    onSelectTag: (String) -> Unit,
) {
    val best = group.bestServer
    val groupSelected = !isAutoSelected && group.servers.any { it.tag == selectedTag }
    val title = when {
        group.city.isNotBlank() && group.country.isNotBlank() -> "${group.city}, ${group.country}"
        group.country.isNotBlank() -> group.country
        group.city.isNotBlank() -> group.city
        else -> best.tag
    }
    val extraMeta = buildList {
        if (group.servers.size > 1) add("${group.servers.size} ${copy.configsEndpointsLabel}")
        add(best.type.ifBlank { "Lantern" }.uppercase())
    }.joinToString(" • ")

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        ServerConfigRow(
            flag = LanternServers.countryFlag(group.countryCode),
            title = title,
            subtitle = extraMeta,
            protocolBadge = "",
            protocolKind = "",
            status = best.status,
            delayMs = best.delayMs,
            selected = groupSelected,
            pulseAlpha = pulseAlpha,
            copy = copy,
            isAutoRow = false,
            nodeCount = group.servers.size,
            expanded = expanded,
            onToggleExpand = if (group.servers.size > 1) onToggleExpand else null,
            onClick = { onSelectTag(best.tag) },
        )

        AnimatedVisibility(visible = expanded && group.servers.size > 1) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 4.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                group.servers.forEach { node ->
                    val nodeSub = listOfNotNull(
                        node.type.takeIf { it.isNotBlank() }?.uppercase(),
                        node.serverHost.takeIf { it.isNotBlank() },
                    ).joinToString(" • ").ifBlank { node.tag }
                    ServerConfigRow(
                        flag = "•",
                        title = node.tag,
                        subtitle = nodeSub,
                        protocolBadge = "",
                        protocolKind = "",
                        status = node.status,
                        delayMs = node.delayMs,
                        selected = !isAutoSelected && node.tag == selectedTag,
                        pulseAlpha = pulseAlpha,
                        copy = copy,
                        isAutoRow = false,
                        nodeCount = 0,
                        expanded = false,
                        onToggleExpand = null,
                        onClick = { onSelectTag(node.tag) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ServerConfigRow(
    flag: String,
    title: String,
    subtitle: String,
    protocolBadge: String,
    protocolKind: String,
    status: ServerProbeStatus,
    delayMs: Int,
    selected: Boolean,
    pulseAlpha: Float,
    copy: AimobixCopy,
    isAutoRow: Boolean,
    nodeCount: Int,
    expanded: Boolean,
    onToggleExpand: (() -> Unit)?,
    isProtonRow: Boolean = false,
    onTestSingle: (() -> Unit)? = null,
    isSingleTesting: Boolean = false,
    onExportOvpn: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val accent = when {
        selected -> AimobixColors.ConnectedGreen
        status == ServerProbeStatus.ONLINE_FAST -> AimobixColors.ConnectedGreen
        status == ServerProbeStatus.ONLINE_SLOW -> AimobixColors.AmberGold
        status == ServerProbeStatus.TESTING -> AimobixColors.AmberMid
        status == ServerProbeStatus.FAILED -> AimobixColors.ErrorRed
        else -> Color(0xFF94A3B8)
    }

    val protoColor = when (protocolKind) {
        ProtonProtocol.WIREGUARD.key -> AimobixColors.ConnectedGreen
        ProtonProtocol.OPENVPN_UDP.key -> Color(0xFFFBBF24)
        ProtonProtocol.OPENVPN_TCP.key -> Color(0xFFA78BFA)
        else -> Color(0xFF60A5FA)
    }

    val statusText = when {
        isAutoRow && status == ServerProbeStatus.TESTING -> copy.configsTesting
        isAutoRow -> ""
        status == ServerProbeStatus.TESTING -> "…"
        status == ServerProbeStatus.ONLINE_FAST || status == ServerProbeStatus.ONLINE_SLOW -> "${delayMs}ms"
        status == ServerProbeStatus.FAILED -> copy.configsFailed
        else -> copy.configsUntested
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .glassSurface(
                shape = RoundedCornerShape(16.dp),
                topAlpha = if (selected) 0.16f else 0.08f,
                bottomAlpha = if (selected) 0.06f else 0.02f,
                borderTopAlpha = if (selected) 0.48f else 0.20f,
                borderBottomAlpha = 0.08f,
                accentTint = if (selected) AimobixColors.ConnectedGreen else Color(0xFF8AB4FF),
                borderWidth = if (selected) 1.2.dp else 0.85.dp,
                tintColor = if (selected) Color(0xFF0A241A) else Color(0xFF141826),
                tintAlpha = 0.90f,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(0.7.dp, Color.White.copy(alpha = 0.18f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = flag, fontSize = 15.sp, color = AimobixColors.TextPrimary)
                }
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            text = title,
                            fontSize = 12.2.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (protocolBadge.isNotBlank()) {
                            Text(
                                text = protocolBadge,
                                fontSize = 8.8.sp,
                                fontWeight = FontWeight.Bold,
                                color = protoColor,
                                maxLines = 1,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(protoColor.copy(alpha = 0.16f))
                                    .border(0.6.dp, protoColor.copy(alpha = 0.44f), RoundedCornerShape(percent = 50))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            fontSize = 9.5.sp,
                            fontFamily = if (!isAutoRow) FontFamily.Monospace else FontFamily.Default,
                            color = AimobixColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (isProtonRow && status != ServerProbeStatus.UNTESTED) {
                Box(
                    modifier = Modifier
                        .padding(start = 6.dp)
                        .size(8.dp)
                        .graphicsLayer { alpha = if (status == ServerProbeStatus.TESTING) pulseAlpha else 1f }
                        .clip(CircleShape)
                        .background(accent),
                )
            }

            if (selected) {
                Box(
                    modifier = Modifier
                        .padding(start = 6.dp)
                        .size(19.dp)
                        .clip(CircleShape)
                        .background(AimobixColors.ConnectedGreen),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ui_check),
                        contentDescription = copy.active,
                        tint = Color.Black,
                        modifier = Modifier.size(11.dp),
                    )
                }
            }
        }

        // Action row right inside each config item: latency badge (hidden on Proton to keep rows number-free) | Test | OVPN | Expand
        if (!isAutoRow && ((!isProtonRow && statusText.isNotEmpty()) || onTestSingle != null || onExportOvpn != null || onToggleExpand != null)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isProtonRow && statusText.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(accent.copy(alpha = 0.14f))
                            .border(0.6.dp, accent.copy(alpha = 0.34f), RoundedCornerShape(percent = 50))
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(5.5.dp)
                                .graphicsLayer { alpha = if (status == ServerProbeStatus.TESTING) pulseAlpha else 1f }
                                .clip(CircleShape)
                                .background(accent),
                        )
                        Text(
                            text = statusText,
                            fontSize = 9.5.sp,
                            fontFamily = if (delayMs > 0 && status != ServerProbeStatus.FAILED) FontFamily.Monospace else FontFamily.Default,
                            fontWeight = FontWeight.SemiBold,
                            color = accent,
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                }

                if (onTestSingle != null) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(AimobixColors.AmberGold.copy(alpha = 0.16f))
                            .border(0.6.dp, AimobixColors.AmberGold.copy(alpha = 0.44f), RoundedCornerShape(percent = 50))
                            .clickable(enabled = !isSingleTesting, onClick = onTestSingle)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (isSingleTesting) {
                            CircularProgressIndicator(
                                color = AimobixColors.AmberGold,
                                strokeWidth = 1.4.dp,
                                modifier = Modifier.size(9.dp),
                            )
                        }
                        Text(
                            text = copy.testLabel,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = AimobixColors.AmberGold,
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                }

                if (onExportOvpn != null) {
                    Text(
                        text = copy.protonExportOvpn,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFA78BFA),
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(Color(0xFF8B5CF6).copy(alpha = 0.20f))
                            .border(0.6.dp, Color(0xFF8B5CF6).copy(alpha = 0.45f), RoundedCornerShape(percent = 50))
                            .clickable(onClick = onExportOvpn)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }

                if (onToggleExpand != null && nodeCount > 1) {
                    Text(
                        text = if (expanded) "▲" else "▼",
                        fontSize = 9.sp,
                        color = AimobixColors.TextSecondary,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.08f))
                            .clickable(onClick = onToggleExpand)
                            .padding(horizontal = 7.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}
