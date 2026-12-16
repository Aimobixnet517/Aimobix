package io.aimobix.vpn.ui.components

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.LanternServers
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.ServerLocationGroup
import io.aimobix.vpn.model.ServerProbeStatus
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.launch

/**
 * High-opacity frosted liquid-glass Lantern locations sheet:
 *  - ZERO background bleed-through (tintAlpha=0.95f + scrim=0.74f + API 31+ backdrop blur).
 *  - Groups official Lantern servers by Country/City just like Lantern itself (representative
 *    best node per location + expandable sub-list so every single endpoint is accessible).
 *  - Separates non-Lantern / auxiliary endpoints beneath so nothing from the core is hidden.
 *  - Strictly MANUAL refresh: opening this sheet never auto-refreshes or auto-tests; user taps
 *    the Update button to call `sendConfigRequest` + `getAvailableServers` + `runURLTests`.
 */
@Composable
fun LanternConfigsSheet(
    visible: Boolean,
    configs: List<ServerConfigItem>,
    selectedTag: String,
    isTesting: Boolean,
    copy: AimobixCopy,
    isProtonMode: Boolean = false,
    onSelectConfig: (String) -> Unit,
    onManualUpdate: () -> Unit,
    onExportOvpn: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dragOffsetY = remember { Animatable(0f) }
    val dismissThresholdPx = with(density) { 100.dp.toPx() }
    val expandedLocations = remember { mutableStateMapOf<String, Boolean>() }

    LaunchedEffect(visible) {
        if (visible) dragOffsetY.snapTo(0f)
    }

    val allGroups = remember(configs) {
        LanternServers.groupByLocation(configs)
    }
    val lanternGroups = remember(allGroups) { allGroups.filter { it.isLanternGroup } }
    val nonLanternNodes = remember(allGroups) {
        allGroups.filterNot { it.isLanternGroup }.flatMap { it.servers }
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
                .padding(start = 12.dp, end = 12.dp, bottom = 104.dp, top = 72.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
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
                        tintAlpha = 0.95f,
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
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            ) {
                // Drag handle
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 12.dp)
                        .width(42.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.34f)),
                )

                // Header with manual Update button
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
                        ConfigsGlassBadge(size = 34.dp, isActive = isTesting || configs.any { it.delayMs > 0 })
                        Column {
                            Text(
                                text = if (isProtonMode) copy.protonConfigsTitle else copy.configsSheetTitle,
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = AimobixColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (isTesting) {
                                    copy.configsTesting
                                } else {
                                    "${lanternGroups.size} • ${configs.size} ${copy.configsEndpointsLabel}"
                                },
                                fontSize = 10.5.sp,
                                color = if (isTesting) AimobixColors.AmberGold else AimobixColors.TextSecondary,
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                                    onManualUpdate()
                                }
                                .padding(horizontal = 11.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier.graphicsLayer {
                                    rotationZ = if (isTesting) spin else 0f
                                },
                            ) {
                                RefreshGlassGlyph(tint = AimobixColors.AmberGold, size = 14.dp)
                            }
                            Text(
                                text = if (isTesting) copy.updatingLabel else copy.updateLabel,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.AmberGold,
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
                }

                if (isTesting) {
                    Spacer(modifier = Modifier.height(10.dp))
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
                } else {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (isProtonMode) copy.protonConfigsUpdateHint else copy.configsUpdateHint,
                        fontSize = 10.5.sp,
                        color = AimobixColors.TextSecondary.copy(alpha = 0.86f),
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                val isAutoSelected = selectedTag.isBlank() || selectedTag == LanternServers.AUTO_TAG
                ServerConfigRow(
                    flag = "✨",
                    title = copy.configsAutoTitle,
                    subtitle = copy.configsAutoDesc,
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

                Spacer(modifier = Modifier.height(10.dp))

                if (lanternGroups.isEmpty() && nonLanternNodes.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = when {
                                isTesting -> copy.configsTesting
                                isProtonMode -> copy.protonConfigsEmpty
                                else -> copy.configsEmpty
                            },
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
                                onExportOvpn = onExportOvpn,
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
    onExportOvpn: ((String) -> Unit)? = null,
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
        add(best.protocolBadge.ifBlank { best.type.ifBlank { "Lantern" }.uppercase() })
        if (best.loadPercent >= 0) add("${best.loadPercent}% load")
    }.joinToString(" • ")

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        ServerConfigRow(
            flag = LanternServers.countryFlag(group.countryCode),
            title = title,
            subtitle = extraMeta,
            status = best.status,
            delayMs = best.delayMs,
            selected = groupSelected,
            pulseAlpha = pulseAlpha,
            copy = copy,
            isAutoRow = false,
            nodeCount = group.servers.size,
            expanded = expanded,
            onToggleExpand = if (group.servers.size > 1) onToggleExpand else null,
            onExportOvpn = if (best.canExportOvpn && onExportOvpn != null) ({ onExportOvpn(best.tag) }) else null,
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
                        node.protocolBadge.ifBlank { node.type.takeIf { it.isNotBlank() }?.uppercase().orEmpty() }.takeIf { it.isNotBlank() },
                        node.loadPercent.takeIf { it >= 0 }?.let { "${it}% load" },
                        node.serverHost.takeIf { it.isNotBlank() },
                    ).joinToString(" • ").ifBlank { node.tag }
                    ServerConfigRow(
                        flag = "•",
                        title = node.tag,
                        subtitle = nodeSub,
                        status = node.status,
                        delayMs = node.delayMs,
                        selected = !isAutoSelected && node.tag == selectedTag,
                        pulseAlpha = pulseAlpha,
                        copy = copy,
                        isAutoRow = false,
                        nodeCount = 0,
                        expanded = false,
                        onToggleExpand = null,
                        onExportOvpn = if (node.canExportOvpn && onExportOvpn != null) ({ onExportOvpn(node.tag) }) else null,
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
    status: ServerProbeStatus,
    delayMs: Int,
    selected: Boolean,
    pulseAlpha: Float,
    copy: AimobixCopy,
    isAutoRow: Boolean,
    nodeCount: Int,
    expanded: Boolean,
    onToggleExpand: (() -> Unit)?,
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

    val statusText = when {
        isAutoRow && status == ServerProbeStatus.TESTING -> copy.configsTesting
        isAutoRow -> ""
        status == ServerProbeStatus.TESTING -> copy.configsTesting
        status == ServerProbeStatus.ONLINE_FAST || status == ServerProbeStatus.ONLINE_SLOW -> "$delayMs ms"
        status == ServerProbeStatus.FAILED -> copy.configsFailed
        else -> copy.configsUntested
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .glassSurface(
                shape = RoundedCornerShape(18.dp),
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
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.08f))
                    .border(0.7.dp, Color.White.copy(alpha = 0.18f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = flag, fontSize = 16.sp, color = AimobixColors.TextPrimary)
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AimobixColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(1.dp))
                Text(
                    text = subtitle,
                    fontSize = 10.sp,
                    fontFamily = if (!isAutoRow) FontFamily.Monospace else FontFamily.Default,
                    color = AimobixColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(modifier = Modifier.width(6.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (statusText.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .background(accent.copy(alpha = 0.14f))
                        .border(0.6.dp, accent.copy(alpha = 0.34f), RoundedCornerShape(percent = 50))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .graphicsLayer { alpha = if (status == ServerProbeStatus.TESTING) pulseAlpha else 1f }
                            .clip(CircleShape)
                            .background(accent),
                    )
                    Text(
                        text = statusText,
                        fontSize = 10.sp,
                        fontFamily = if (delayMs > 0 && status != ServerProbeStatus.FAILED) FontFamily.Monospace else FontFamily.Default,
                        fontWeight = FontWeight.SemiBold,
                        color = accent,
                    )
                }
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
                        .padding(horizontal = 7.dp, vertical = 4.dp),
                )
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
                        .padding(horizontal = 7.dp, vertical = 5.dp),
                )
            }

            if (selected) {
                Box(
                    modifier = Modifier
                        .size(21.dp)
                        .clip(CircleShape)
                        .background(AimobixColors.ConnectedGreen),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ui_check),
                        contentDescription = copy.active,
                        tint = Color.Black,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
    }
}
