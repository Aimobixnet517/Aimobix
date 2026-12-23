package io.aimobix.vpn.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.runtime.key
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
import io.aimobix.vpn.engine.lantern.LanternServers
import io.aimobix.vpn.engine.proton.ProtonProtocol
import io.aimobix.vpn.engine.proton.ProtonStore
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.ServerLocationGroup
import io.aimobix.vpn.model.ServerProbeStatus
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * High-opacity frosted liquid-glass configs sheet serving BOTH Lantern AND Proton VPN:
 *  - In **Lantern** mode: groups locations by Country/City with expandable endpoints + manual Update.
 *  - In **Proton** mode: shows EVERY config across ALL countries with color-coded protocol badges
 *    right beside each config (`WireGuard`, `OpenVPN UDP`, `OpenVPN TCP`), live protocol filter chips,
 *    search box, **Test All**, AND a **per-config `Test` button** beside every single entry!
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LanternConfigsSheet(
    visible: Boolean,
    configs: List<ServerConfigItem>,
    selectedTag: String,
    isTesting: Boolean,
    testingTags: Set<String> = emptySet(),
    copy: AimobixCopy,
    isProtonMode: Boolean = false,
    isMozillaMode: Boolean = false,
    isSlipnetMode: Boolean = false,
    slipnetAutoRunning: Boolean = false,
    onSlipnetAuto: (() -> Unit)? = null,
    activeConfigTag: String = "",
    onSelectConfig: (String) -> Unit,
    onSelectAutoConfig: ((String) -> Unit)? = null,
    onProtocolFilterChange: ((String) -> Unit)? = null,
    onManualUpdate: (String) -> Unit,
    onTestAll: ((String) -> Unit)? = null,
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
    val animatedConfigRows = remember { mutableStateMapOf<String, Boolean>() }
    val protonRowPositions = remember { mutableStateMapOf<String, Int>() }
    val lanternRowPositions = remember { mutableStateMapOf<String, Int>() }

    var searchQuery by remember { mutableStateOf("") }
    // SlipNet channel filter: all / plain (works keyless) / encrypted (needs the key).
    var slipnetFilter by remember { mutableStateOf("all") }
    // Keep the Auto tab/protocol choice in sync across sheet closes and process restarts.
    var protoFilter by remember(isProtonMode) {
        mutableStateOf(if (isProtonMode) ProtonStore.getSelectedProtocolFilter() else "all")
    }

    if (visible) {
        BackHandler { onDismiss() }
    }

    LaunchedEffect(visible) {
        if (visible) {
            dragOffsetY.snapTo(0f)
            animatedConfigRows.clear()
        }
    }

    // Lantern grouped view
    val allGroups = remember(configs, isProtonMode) {
        if (isProtonMode) emptyList() else LanternServers.groupByLocation(configs)
    }
    val lanternGroups = remember(allGroups) { allGroups.filter { it.isLanternGroup } }
    val nonLanternNodes = remember(allGroups) {
        allGroups.filterNot { it.isLanternGroup }.flatMap { it.servers }
    }
    // SlipNet tab filter: all / plain / enc (matched on the badge the engine publishes)
    val slipnetFiltered = remember(nonLanternNodes, isSlipnetMode, slipnetFilter, searchQuery) {
        if (!isSlipnetMode) return@remember nonLanternNodes
        val q = searchQuery.trim().lowercase()
        nonLanternNodes.filter { item ->
            val isEnc = item.protocolBadge.contains("ENC", ignoreCase = true)
            val tabOk = when (slipnetFilter) {
                "plain" -> !isEnc
                "enc" -> isEnc
                else -> true
            }
            val searchOk = q.isEmpty() ||
                item.country.lowercase().contains(q) ||
                item.countryCode.lowercase().contains(q) ||
                item.city.lowercase().contains(q) ||
                item.serverName.lowercase().contains(q) ||
                item.tag.lowercase().contains(q) ||
                item.serverHost.lowercase().contains(q) ||
                item.protocolBadge.lowercase().contains(q)
            tabOk && searchOk
        }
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
                item.serverName.lowercase().contains(q) ||
                item.tag.lowercase().contains(q) ||
                item.serverHost.lowercase().contains(q) ||
                item.protocolBadge.lowercase().contains(q)
            protoOk && searchOk
        }
    }
    val activeProtonConfig = remember(configs, activeConfigTag) {
        if (activeConfigTag.isBlank()) null else configs.firstOrNull { it.tag == activeConfigTag }
    }
    val protonRowOrder = remember(protonFiltered) {
        protonFiltered.mapIndexed { index, item -> item.tag to index }.toMap()
    }
    val isAutoProbeRunning = isTesting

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
                                    onManualUpdate(if (isProtonMode) protoFilter else "all")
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

                if (isSlipnetMode) {
                    Spacer(modifier = Modifier.height(8.dp))
                    // Search bar (same shape as the Proton sheet)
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
                                text = "جستجو در کانفیگ‌ها…",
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
                    // Channel filter tabs: همه / ساده (بدون کلید) / رمزنگاری‌شده (نیازمند کلید)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val encCount = configs.count { it.protocolBadge.contains("ENC", ignoreCase = true) }
                            val plainCount = configs.size - encCount
                            ProtocolFilterChip(
                                label = "همه (${configs.size})",
                                selected = slipnetFilter == "all",
                                accent = AimobixColors.AmberGold,
                                onClick = { slipnetFilter = "all" },
                            )
                            ProtocolFilterChip(
                                label = "ساده ($plainCount)",
                                selected = slipnetFilter == "plain",
                                accent = AimobixColors.ConnectedGreen,
                                onClick = { slipnetFilter = "plain" },
                            )
                            ProtocolFilterChip(
                                label = "رمزنگاری‌شده ENC ($encCount)",
                                selected = slipnetFilter == "enc",
                                accent = Color(0xFFA78BFA),
                                onClick = { slipnetFilter = "enc" },
                            )
                        }
                    }

                    // «خودکار» — test every config and pick the first that answers.
                    if (onSlipnetAuto != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (slipnetAutoRunning) {
                                        AimobixColors.AmberGold.copy(alpha = 0.16f)
                                    } else {
                                        Color(0xFF0E7490).copy(alpha = 0.35f)
                                    },
                                )
                                .border(
                                    0.9.dp,
                                    if (slipnetAutoRunning) {
                                        AimobixColors.AmberGold.copy(alpha = 0.65f)
                                    } else {
                                        Color(0xFF22D3EE).copy(alpha = 0.70f)
                                    },
                                    RoundedCornerShape(12.dp),
                                )
                                .clickable(enabled = !slipnetAutoRunning) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSlipnetAuto()
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            Text(
                                text = if (slipnetAutoRunning) "⏳" else "⚡",
                                fontSize = 15.sp,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (slipnetAutoRunning) "در حال تست خودکار کانفیگ‌ها…" else "تست و انتخاب خودکار",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = AimobixColors.TextPrimary,
                                )
                                Text(
                                    text = if (slipnetAutoRunning) {
                                        "کانفیگ‌ها یک‌به‌یک امتحان می‌شوند؛ اولین تونلی که بالا بیاید انتخاب می‌شود"
                                    } else {
                                        "همه را امتحان می‌کند و بهترین/سریع‌ترین را خودش انتخاب می‌کند"
                                    },
                                    fontSize = 9.5.sp,
                                    color = AimobixColors.TextSecondary,
                                )
                            }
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
                    // Protocol filter chips + pinned per-tab Test button right beside WireGuard / OpenVPN UDP / TCP!
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            // Persist every tab change immediately: Connect reads the stored
                            // filter, so a chip tap that only lives in local state made the
                            // OpenVPN tabs silently fall back to the stored WireGuard filter.
                            ProtocolFilterChip(
                                label = copy.protonFilterAll,
                                selected = protoFilter == "all",
                                accent = AimobixColors.AmberGold,
                                onClick = {
                                    protoFilter = "all"
                                    onProtocolFilterChange?.invoke("all")
                                },
                            )
                            ProtocolFilterChip(
                                label = "WireGuard",
                                selected = protoFilter == ProtonProtocol.WIREGUARD.key,
                                accent = AimobixColors.ConnectedGreen,
                                onClick = {
                                    protoFilter = ProtonProtocol.WIREGUARD.key
                                    onProtocolFilterChange?.invoke(ProtonProtocol.WIREGUARD.key)
                                },
                            )
                            ProtocolFilterChip(
                                label = "OpenVPN UDP",
                                selected = protoFilter == ProtonProtocol.OPENVPN_UDP.key,
                                accent = Color(0xFFFBBF24),
                                onClick = {
                                    protoFilter = ProtonProtocol.OPENVPN_UDP.key
                                    onProtocolFilterChange?.invoke(ProtonProtocol.OPENVPN_UDP.key)
                                },
                            )
                            ProtocolFilterChip(
                                label = "OpenVPN TCP",
                                selected = protoFilter == ProtonProtocol.OPENVPN_TCP.key,
                                accent = Color(0xFFA78BFA),
                                onClick = {
                                    protoFilter = ProtonProtocol.OPENVPN_TCP.key
                                    onProtocolFilterChange?.invoke(ProtonProtocol.OPENVPN_TCP.key)
                                },
                            )
                        }
                        if (onTestAll != null) {
                            val activeProtoLabel = when (protoFilter) {
                                ProtonProtocol.WIREGUARD.key -> "WG"
                                ProtonProtocol.OPENVPN_UDP.key -> "UDP"
                                ProtonProtocol.OPENVPN_TCP.key -> "TCP"
                                else -> copy.protonFilterAll
                            }
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(AimobixColors.ConnectedGreen.copy(alpha = 0.22f))
                                    .border(0.8.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.60f), RoundedCornerShape(percent = 50))
                                    .clickable(enabled = !isTesting && configs.isNotEmpty()) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onTestAll(protoFilter)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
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
                                    text = if (isTesting) copy.testingLabel else "${copy.testLabel} $activeProtoLabel",
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = AimobixColors.ConnectedGreen,
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    if (activeConfigTag.isNotBlank()) {
                        val activeName = activeProtonConfig?.serverName?.takeIf { it.isNotBlank() }
                            ?: activeProtonConfig?.city?.takeIf { it.isNotBlank() }
                            ?: activeConfigTag.removePrefix("proton_")
                        val activeMeta = listOfNotNull(
                            activeProtonConfig?.country?.takeIf { it.isNotBlank() },
                            activeProtonConfig?.protocolBadge?.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(AimobixColors.ConnectedGreen.copy(alpha = 0.12f))
                                .border(0.8.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.40f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${copy.active}: $activeName",
                                    fontSize = 10.8.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = AimobixColors.ConnectedGreen,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (activeMeta.isNotBlank()) {
                                    Text(
                                        text = activeMeta,
                                        fontSize = 9.4.sp,
                                        color = AimobixColors.TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    val tabFailedAll = !isTesting &&
                        protonFiltered.isNotEmpty() &&
                        protonFiltered.all { it.status == ServerProbeStatus.FAILED }
                    val isOvpnTab = protoFilter == ProtonProtocol.OPENVPN_UDP.key || protoFilter == ProtonProtocol.OPENVPN_TCP.key
                    val bannerText = when {
                        tabFailedAll ->
                            if (copy.protonFilterAll == "همه") "آزمایش دسترسی TCP/TLS نتیجه‌ای نداشت (0/${protonFiltered.size})؛ این تست handshake تونل نیست و اتصال واقعی هنگام Connect تأیید می‌شود."
                            else "No TCP/TLS reachability result (0/${protonFiltered.size}); this is not a VPN handshake. Connect verifies the actual tunnel."
                        isOvpnTab ->
                            if (copy.protonFilterAll == "همه") "Auto در همین تب OpenVPN را آزمایش و وصل می‌کند؛ برای دریافت فایل .ovpn ردیف را نگه دارید."
                            else "Auto tests and connects with this OpenVPN protocol; long-press a row to export its .ovpn file."
                        else -> copy.protonLongPressHint
                    }
                    Text(
                        text = bannerText,
                        fontSize = 10.sp,
                        color = if (tabFailedAll) AimobixColors.AmberGold else AimobixColors.TextSecondary.copy(alpha = 0.88f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (isMozillaMode) {
                            if (copy.protonFilterAll == "همه")
                                "موزیلا کشور را انتخاب می‌کند، نه شهر دقیق؛ تغییر سرور در اتصال بعدی اعمال می‌شود."
                            else "Mozilla selects a country, not a specific city; changes apply on reconnect."
                        } else copy.configsUpdateHint,
                        fontSize = 10.5.sp,
                        color = AimobixColors.TextSecondary.copy(alpha = 0.86f),
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                val isAutoSelected = selectedTag.isBlank() || selectedTag == LanternServers.AUTO_TAG
                val fastestProton = remember(configs, isProtonMode, protoFilter) {
                    if (!isProtonMode) null
                    else configs
                        .filter {
                            (protoFilter == "all" || it.protocolKind == protoFilter) &&
                                it.delayMs > 0 && it.status != ServerProbeStatus.FAILED
                        }
                        .minByOrNull { it.delayMs }
                }
                val autoProtocolBadge = when (protoFilter) {
                    ProtonProtocol.WIREGUARD.key -> ProtonProtocol.WIREGUARD.badge
                    ProtonProtocol.OPENVPN_UDP.key -> ProtonProtocol.OPENVPN_UDP.badge
                    ProtonProtocol.OPENVPN_TCP.key -> ProtonProtocol.OPENVPN_TCP.badge
                    else -> copy.protonFilterAll
                }
                ServerConfigRow(
                    flag = "✨",
                    title = copy.configsAutoTitle,
                    subtitle = if (isProtonMode) {
                        val isFaCopy = copy.protonFilterAll == "همه"
                        when {
                            fastestProton != null ->
                                if (isFaCopy) "سریع‌ترین در $autoProtocolBadge: ${fastestProton.country} (${fastestProton.delayMs}ms) — با همان پروتکل وصل می‌شود"
                                else "Fastest in $autoProtocolBadge: ${fastestProton.country} (${fastestProton.delayMs}ms) — connects using that protocol"
                            else ->
                                if (isFaCopy) "بهترین گزینه از مجموعهٔ $autoProtocolBadge پس از تست واقعی انتخاب می‌شود"
                                else "Auto picks the best measured server from $autoProtocolBadge; Connect verifies the VPN tunnel"
                        }
                    } else copy.configsAutoDesc,
                    protocolBadge = if (isProtonMode) autoProtocolBadge else "",
                    protocolKind = if (isProtonMode && protoFilter != "all") protoFilter else "",
                    status = if (isAutoProbeRunning) ServerProbeStatus.TESTING else ServerProbeStatus.ONLINE_FAST,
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
                        if (isProtonMode && onSelectAutoConfig != null) {
                            onSelectAutoConfig(protoFilter)
                        } else {
                            onSelectConfig(LanternServers.AUTO_TAG)
                        }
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
                        // Classify & sort strictly: working pinged servers FIRST (lowest RTT -> highest),
                        // then untested, then failed — matching Auto Mode's exact connection order.
                        val countryGroups = remember(protonFiltered, activeConfigTag) {
                            protonFiltered
                                .groupBy { item ->
                                    item.country
                                        .replace(Regex("[0-9#]+"), "")
                                        .trim()
                                        .ifBlank { item.countryCode.ifBlank { "Proton" } }
                                }
                                .entries
                                .map { (countryName, list) ->
                                    val sortedNodes = list.sortedWith(
                                        compareBy<ServerConfigItem>(
                                            {
                                                when {
                                                    it.status == ServerProbeStatus.FAILED -> 2
                                                    it.delayMs > 0 -> 0
                                                    else -> 1
                                                }
                                            },
                                            { if (it.delayMs > 0 && it.status != ServerProbeStatus.FAILED) it.delayMs else Int.MAX_VALUE },
                                            { it.tag },
                                        )
                                    )
                                    val bestPing = sortedNodes
                                        .firstOrNull { it.delayMs > 0 && it.status != ServerProbeStatus.FAILED }
                                        ?.delayMs ?: Int.MAX_VALUE
                                    val bucket = when {
                                        bestPing < Int.MAX_VALUE -> 0
                                        sortedNodes.all { it.status == ServerProbeStatus.FAILED } -> 2
                                        else -> 1
                                    }
                                    val cc = sortedNodes.firstOrNull { it.countryCode.isNotBlank() }?.countryCode.orEmpty()
                                    val hasSelected = (!isAutoSelected && sortedNodes.any { it.tag == selectedTag }) ||
                                        sortedNodes.any { it.tag == activeConfigTag }
                                    Triple(bucket, bestPing, countryName) to (Triple(countryName, cc, sortedNodes) to hasSelected)
                                }
                                .sortedWith(
                                    compareBy(
                                        { it.first.first },
                                        { it.first.second },
                                        { it.first.third },
                                    )
                                )
                                .map { it.second }
                        }

                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(countryGroups, key = { "pcc_${it.first.first}" }) { (groupTriple, hasSelected) ->
                                val (countryName, cc, nodesInCountry) = groupTriple
                                val expandKey = "proton_cc_$countryName"
                                val isExpanded = expandedLocations[expandKey]
                                    ?: (searchQuery.isNotBlank() || hasSelected)
                                val byProto = listOf(
                                    ProtonProtocol.WIREGUARD,
                                    ProtonProtocol.OPENVPN_UDP,
                                    ProtonProtocol.OPENVPN_TCP,
                                ).mapNotNull { proto ->
                                    val matches = nodesInCountry.filter { it.protocolKind == proto.key }
                                    if (matches.isEmpty()) null else proto to matches
                                }
                                val anyProtoTesting = nodesInCountry.any {
                                    isTesting || it.isTesting || it.tag in testingTags
                                }
                                val bestStatus = when {
                                    anyProtoTesting -> ServerProbeStatus.TESTING
                                    nodesInCountry.any { it.status == ServerProbeStatus.ONLINE_FAST } -> ServerProbeStatus.ONLINE_FAST
                                    nodesInCountry.any { it.status == ServerProbeStatus.ONLINE_SLOW } -> ServerProbeStatus.ONLINE_SLOW
                                    nodesInCountry.any { it.status == ServerProbeStatus.FAILED } -> ServerProbeStatus.FAILED
                                    else -> ServerProbeStatus.UNTESTED
                                }

                                Column(
                                    modifier = Modifier
                                        .animateItem()
                                        .fillMaxWidth()
                                        .glassSurface(
                                            shape = RoundedCornerShape(16.dp),
                                            topAlpha = if (hasSelected) 0.14f else 0.08f,
                                            bottomAlpha = 0.02f,
                                            borderTopAlpha = if (hasSelected) 0.44f else 0.18f,
                                            borderBottomAlpha = 0.08f,
                                            accentTint = if (hasSelected) AimobixColors.ConnectedGreen else Color(0xFF8AB4FF),
                                            borderWidth = if (hasSelected) 1.15.dp else 0.8.dp,
                                            tintColor = if (hasSelected) Color(0xFF0A241A) else Color(0xFF141826),
                                            tintAlpha = 0.90f,
                                        )
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                expandedLocations[expandKey] = !isExpanded
                                            },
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
                                                Text(text = LanternServers.countryFlag(cc), fontSize = 15.sp)
                                            }
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = countryName,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = AimobixColors.TextPrimary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                    modifier = Modifier.padding(top = 2.dp),
                                                ) {
                                                    byProto.forEach { (proto, _) ->
                                                        val pColor = when (proto) {
                                                            ProtonProtocol.WIREGUARD -> AimobixColors.ConnectedGreen
                                                            ProtonProtocol.OPENVPN_UDP -> Color(0xFFFBBF24)
                                                            ProtonProtocol.OPENVPN_TCP -> Color(0xFFA78BFA)
                                                        }
                                                        Text(
                                                            text = proto.badge,
                                                            fontSize = 8.4.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = pColor,
                                                            modifier = Modifier
                                                                .clip(RoundedCornerShape(percent = 50))
                                                                .background(pColor.copy(alpha = 0.14f))
                                                                .border(0.5.dp, pColor.copy(alpha = 0.36f), RoundedCornerShape(percent = 50))
                                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            if (bestStatus != ServerProbeStatus.UNTESTED) {
                                                val bestPing = nodesInCountry
                                                    .filter { it.delayMs > 0 && it.status != ServerProbeStatus.FAILED }
                                                    .minOfOrNull { it.delayMs } ?: 0
                                                val pillColor = when (bestStatus) {
                                                    ServerProbeStatus.ONLINE_FAST -> AimobixColors.ConnectedGreen
                                                    ServerProbeStatus.ONLINE_SLOW -> AimobixColors.AmberGold
                                                    ServerProbeStatus.TESTING -> AimobixColors.AmberMid
                                                    else -> AimobixColors.ErrorRed
                                                }
                                                val pillText = when {
                                                    bestStatus == ServerProbeStatus.TESTING -> "…"
                                                    bestPing > 0 -> "${bestPing}ms"
                                                    else -> copy.configsFailed
                                                }
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(percent = 50))
                                                        .background(pillColor.copy(alpha = 0.14f))
                                                        .border(0.6.dp, pillColor.copy(alpha = 0.36f), RoundedCornerShape(percent = 50))
                                                        .padding(horizontal = 7.dp, vertical = 3.dp),
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(5.5.dp)
                                                            .graphicsLayer { alpha = if (bestStatus == ServerProbeStatus.TESTING) pulseAlpha else 1f }
                                                            .clip(CircleShape)
                                                            .background(pillColor),
                                                    )
                                                    Text(
                                                        text = pillText,
                                                        fontSize = 9.5.sp,
                                                        fontFamily = if (bestPing > 0) FontFamily.Monospace else FontFamily.Default,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = pillColor,
                                                    )
                                                }
                                            }
                                            Text(
                                                text = if (isExpanded) "▲" else "▼",
                                                fontSize = 9.5.sp,
                                                color = AimobixColors.TextSecondary,
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .background(Color.White.copy(alpha = 0.08f))
                                                    .padding(horizontal = 7.dp, vertical = 4.dp),
                                            )
                                        }
                                    }

                                    if (isExpanded) {
                                        byProto.forEach { (proto, protoNodes) ->
                                            val pColor = when (proto) {
                                                ProtonProtocol.WIREGUARD -> AimobixColors.ConnectedGreen
                                                ProtonProtocol.OPENVPN_UDP -> Color(0xFFFBBF24)
                                                ProtonProtocol.OPENVPN_TCP -> Color(0xFFA78BFA)
                                            }
                                            Column(
                                                verticalArrangement = Arrangement.spacedBy(5.dp),
                                                modifier = Modifier.padding(top = 2.dp),
                                            ) {
                                                Text(
                                                    text = proto.badge,
                                                    fontSize = 9.8.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = pColor,
                                                    modifier = Modifier.padding(start = 6.dp),
                                                )
                                                protoNodes.forEachIndexed { rowOrder, node ->
                                                    val rowTesting = node.isTesting || node.tag in testingTags
                                                    val serverLabel = node.serverName.ifBlank { node.city.ifBlank { node.tag } }
                                                    val placementKey = "$protoFilter|$countryName|${proto.key}|${node.tag}"
                                                    key(placementKey) {
                                                        ConfigRowPlacement(placementKey, rowOrder, protonRowPositions) {
                                                            ConfigRowEntrance(
                                                                tag = node.tag,
                                                                order = protonRowOrder[node.tag] ?: 0,
                                                                appearedRows = animatedConfigRows,
                                                            ) {
                                                                ServerConfigRow(
                                                                    flag = LanternServers.countryFlag(node.countryCode),
                                                                    title = countryName,
                                                                    subtitle = serverLabel,
                                                                    protocolBadge = node.protocolBadge,
                                                                    protocolKind = node.protocolKind,
                                                                    status = if (rowTesting) ServerProbeStatus.TESTING else node.status,
                                                                    delayMs = node.delayMs,
                                                                    selected = !isAutoSelected && node.tag == selectedTag,
                                                                    active = node.tag == activeConfigTag,
                                                                    pulseAlpha = pulseAlpha,
                                                                    copy = copy,
                                                                    isAutoRow = false,
                                                                    isProtonRow = true,
                                                                    nodeCount = 0,
                                                                    expanded = false,
                                                                    onToggleExpand = null,
                                                                    onTestSingle = if (onTestSingle != null) ({ onTestSingle(node.tag) }) else null,
                                                                    isSingleTesting = rowTesting,
                                                                    onExportOvpn = null,
                                                                    onLongClick = if (onExportOvpn != null) ({
                                                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                                        onExportOvpn(node.tag)
                                                                    }) else null,
                                                                    onClick = {
                                                                        // Always select on tap (including OpenVPN UDP & TCP)!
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
                    } else if (isSlipnetMode && slipnetFiltered.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (searchQuery.isNotBlank()) "نتیجه‌ای برای «${searchQuery}» نبود"
                                else if (slipnetFilter == "enc") "هیچ کانفیگ رمزنگاری‌شده‌ای در کش نیست — بروزرسانی بزنید"
                                else "هیچ کانفیگ ساده‌ای در کش نیست — بروزرسانی بزنید",
                                fontSize = 12.sp,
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
                                    modifier = Modifier.animateItem(),
                                    group = group,
                                    selectedTag = selectedTag,
                                    isAutoSelected = isAutoSelected,
                                    expanded = expandedLocations[group.key] == true,
                                    pulseAlpha = pulseAlpha,
                                    copy = copy,
                                    rowPositions = lanternRowPositions,
                                    onToggleExpand = {
                                        expandedLocations[group.key] = !(expandedLocations[group.key] ?: false)
                                    },
                                    onSelectTag = { tag ->
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelectConfig(tag)
                                    },
                                )
                            }

                            // A sheet without Lantern groups still lists other engines'
                            // profiles as ordinary independently selectable rows.
                            val visibleNonLantern = if (isSlipnetMode) slipnetFiltered else nonLanternNodes
                            if (visibleNonLantern.isNotEmpty()) {
                                if (lanternGroups.isNotEmpty()) {
                                    item(key = "other_header") {
                                        Text(
                                            text = "${copy.configsOtherSection} (${visibleNonLantern.size})",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = AimobixColors.AmberGold.copy(alpha = 0.88f),
                                            modifier = Modifier.padding(top = 8.dp, bottom = 2.dp, start = 4.dp),
                                        )
                                    }
                                }
                                items(visibleNonLantern, key = { "other_${it.tag}" }) { node ->
                                    val title = when {
                                        node.city.isNotBlank() && node.country.isNotBlank() -> "${node.city}, ${node.country}"
                                        node.country.isNotBlank() -> node.country
                                        node.city.isNotBlank() -> node.city
                                        else -> node.tag
                                    }
                                    val sub = if (isMozillaMode) "" else listOfNotNull(
                                        node.type.takeIf { it.isNotBlank() }?.uppercase(),
                                        node.serverHost.takeIf { it.isNotBlank() },
                                    ).joinToString(" • ").ifBlank { node.tag }
                                    Column(modifier = Modifier.animateItem()) {
                                        ServerConfigRow(
                                            flag = LanternServers.countryFlag(node.countryCode),
                                            title = title,
                                            subtitle = sub,
                                            // Real protocol label beside every non-Lantern
                                            // config — no grouping.
                                            protocolBadge = if (isMozillaMode) "" else node.protocolBadge,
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
                                            onTestSingle = onTestSingle?.let { test -> { test(node.tag) } },
                                            isSingleTesting = node.isTesting || node.tag in testingTags,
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
    modifier: Modifier = Modifier,
    group: ServerLocationGroup,
    selectedTag: String,
    isAutoSelected: Boolean,
    expanded: Boolean,
    pulseAlpha: Float,
    copy: AimobixCopy,
    rowPositions: MutableMap<String, Int>,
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

    Column(
        modifier = modifier.animateContentSize(tween(220, easing = FastOutSlowInEasing)),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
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
                group.servers.forEachIndexed { index, node ->
                    val nodeSub = listOfNotNull(
                        node.type.takeIf { it.isNotBlank() }?.uppercase(),
                        node.serverHost.takeIf { it.isNotBlank() },
                    ).joinToString(" • ").ifBlank { node.tag }
                    val rowKey = "${group.key}|${node.tag}"
                    key(rowKey) {
                        ConfigRowPlacement(rowKey, index, rowPositions) {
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
    }
}

private const val CONFIG_ROW_ESTIMATED_STEP_DP = 73

/**
 * `LocationGroupItem` and Proton's per-country sections use Columns rather than nested
 * scrollable lists. Preserve each keyed row's previous visual slot and animate the inverse
 * displacement when its latency-based order changes.
 */
@Composable
private fun ConfigRowPlacement(
    rowKey: String,
    order: Int,
    previousOrders: MutableMap<String, Int>,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val translationY = remember(rowKey) { Animatable(0f) }
    LaunchedEffect(rowKey, order) {
        val previousOrder = previousOrders[rowKey]
        previousOrders[rowKey] = order
        if (previousOrder != null && previousOrder != order) {
            val rowStepPx = with(density) { CONFIG_ROW_ESTIMATED_STEP_DP.dp.toPx() }
            translationY.snapTo((previousOrder - order) * rowStepPx)
            translationY.animateTo(
                targetValue = 0f,
                animationSpec = tween(260, easing = FastOutSlowInEasing),
            )
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { this.translationY = translationY.value },
    ) {
        content()
    }
}

@Composable
private fun ConfigRowEntrance(
    tag: String,
    order: Int,
    appearedRows: MutableMap<String, Boolean>,
    content: @Composable () -> Unit,
) {
    val isVisible = appearedRows[tag] == true
    LaunchedEffect(tag, isVisible) {
        if (!isVisible) {
            delay(order.coerceIn(0, 12) * 18L)
            appearedRows[tag] = true
        }
    }
    AnimatedVisibility(
        visible = isVisible,
        enter = fadeIn(tween(220)) + slideInVertically(
            animationSpec = tween(260, easing = FastOutSlowInEasing),
            initialOffsetY = { fullHeight -> fullHeight / 6 },
        ),
        label = "configRowEntrance",
    ) {
        content()
    }
}

@OptIn(ExperimentalFoundationApi::class)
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
    active: Boolean = false,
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
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val accent = when {
        selected || active -> AimobixColors.ConnectedGreen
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
            .animateContentSize(tween(180, easing = FastOutSlowInEasing))
            .fillMaxWidth()
            .glassSurface(
                shape = RoundedCornerShape(16.dp),
                topAlpha = if (selected || active) 0.16f else 0.08f,
                bottomAlpha = if (selected || active) 0.06f else 0.02f,
                borderTopAlpha = if (selected || active) 0.48f else 0.20f,
                borderBottomAlpha = 0.08f,
                accentTint = if (selected || active) AimobixColors.ConnectedGreen else Color(0xFF8AB4FF),
                borderWidth = if (selected || active) 1.2.dp else 0.85.dp,
                tintColor = if (selected || active) Color(0xFF0A241A) else Color(0xFF141826),
                tintAlpha = 0.90f,
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            )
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
                        if (active) {
                            Text(
                                text = copy.active,
                                fontSize = 8.2.sp,
                                fontWeight = FontWeight.Bold,
                                color = AimobixColors.ConnectedGreen,
                                maxLines = 1,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(AimobixColors.ConnectedGreen.copy(alpha = 0.16f))
                                    .border(0.6.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.42f), RoundedCornerShape(percent = 50))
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

        // Action row right inside each config item: real ping badge | Test | Expand
        if (!isAutoRow && (statusText.isNotEmpty() || onTestSingle != null || onExportOvpn != null || onToggleExpand != null)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (statusText.isNotEmpty()) {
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
