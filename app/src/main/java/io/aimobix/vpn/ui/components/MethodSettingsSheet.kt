package io.aimobix.vpn.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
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
import io.aimobix.vpn.data.InstalledAppsRepository
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.AppRoutingMode
import io.aimobix.vpn.model.InstalledAppInfo
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated Method Settings sheet opened from the HomeScreen tab tied to the active method.
 * Extensible for future methods: Lantern (and future engines) share Smart Routing +
 * full Split Tunnel App Routing (`All apps` vs `All except selected` + FA/EN Iranian app detector).
 */
@Composable
fun MethodSettingsSheet(
    visible: Boolean,
    activeMethod: VpnMethodDescriptor,
    language: AppLanguage,
    smartRouting: Boolean,
    appRoutingMode: AppRoutingMode,
    excludedPackages: Set<String>,
    copy: AimobixCopy,
    onToggleSmartRouting: (Boolean) -> Unit,
    onChangeAppRoutingMode: (AppRoutingMode) -> Unit,
    onUpdateExcludedPackages: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dragOffsetY = remember { Animatable(0f) }
    val dismissThresholdPx = with(density) { 100.dp.toPx() }

    var searchQuery by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(false) }

    LaunchedEffect(visible) {
        if (visible) {
            dragOffsetY.snapTo(0f)
            if (apps.isEmpty()) {
                loadingApps = true
                apps = InstalledAppsRepository.loadApps(context)
                loadingApps = false
            }
        }
    }

    val filteredApps = remember(apps, searchQuery, excludedPackages) {
        val q = searchQuery.trim().lowercase()
        val list = if (q.isEmpty()) {
            apps
        } else {
            apps.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
        list.sortedWith(
            compareByDescending<InstalledAppInfo> { excludedPackages.contains(it.packageName) }
                .thenByDescending { it.isIranian }
                .thenBy { it.label.lowercase() }
        )
    }

    val methodTitle = "${activeMethod.localizedName(language)} — ${copy.methodSettingsTab}"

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
                .padding(start = 12.dp, end = 12.dp, bottom = 104.dp, top = 66.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 600.dp)
                    .graphicsLayer { translationY = dragOffsetY.value.coerceAtLeast(0f) }
                    .glassSurface(
                        shape = RoundedCornerShape(30.dp),
                        topAlpha = 0.14f,
                        bottomAlpha = 0.05f,
                        borderTopAlpha = 0.40f,
                        borderBottomAlpha = 0.12f,
                        accentTint = AimobixColors.AmberMid,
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
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 12.dp)
                        .width(42.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.34f)),
                )

                // Header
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

                // Smart Routing row (domain bypass)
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
                            text = copy.smartRouting,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextPrimary,
                        )
                        Text(
                            text = copy.smartRoutingDesc,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp,
                            color = AimobixColors.TextSecondary,
                        )
                    }
                    GlassToggleSwitch(
                        checked = smartRouting,
                        onCheckedChange = onToggleSmartRouting,
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Split Tunnel section
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = copy.splitTunnelTitle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.AmberGold,
                    )
                    if (appRoutingMode == AppRoutingMode.EXCLUDE_SELECTED) {
                        Text(
                            text = "${excludedPackages.size} ${copy.splitExcludedCount}",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = AimobixColors.ConnectedGreen,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Mode selector: All apps vs All except selected
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(percent = 50))
                        .background(Color.White.copy(alpha = 0.06f))
                        .border(0.8.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(percent = 50))
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ModePill(
                        label = copy.splitAllApps,
                        selected = appRoutingMode == AppRoutingMode.ALL_APPS,
                        modifier = Modifier.weight(1f),
                        onClick = { onChangeAppRoutingMode(AppRoutingMode.ALL_APPS) },
                    )
                    ModePill(
                        label = copy.splitExcludeSelected,
                        selected = appRoutingMode == AppRoutingMode.EXCLUDE_SELECTED,
                        modifier = Modifier.weight(1f),
                        onClick = { onChangeAppRoutingMode(AppRoutingMode.EXCLUDE_SELECTED) },
                    )
                }

                if (appRoutingMode == AppRoutingMode.ALL_APPS) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = copy.splitAllAppsNote,
                        fontSize = 12.sp,
                        color = AimobixColors.TextSecondary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White.copy(alpha = 0.05f))
                            .padding(12.dp),
                    )
                } else {
                    Spacer(modifier = Modifier.height(10.dp))

                    // Auto-select Iranian apps (FA/EN names + package IDs) + Clear
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "🇮🇷 ${copy.splitSelectIranian}",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.Black,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(percent = 50))
                                .background(AimobixColors.ConnectedGreen)
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val detected = InstalledAppsRepository.detectIranianPackages(apps)
                                    onUpdateExcludedPackages(excludedPackages + detected)
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = copy.splitClearApps,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextSecondary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(percent = 50))
                                .background(Color.White.copy(alpha = 0.08f))
                                .border(0.7.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(percent = 50))
                                .clickable {
                                    onUpdateExcludedPackages(emptySet())
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // Search box (FA/EN)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.Black.copy(alpha = 0.44f))
                            .border(0.8.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = copy.splitSearchHint,
                                fontSize = 12.sp,
                                color = AimobixColors.TextSecondary.copy(alpha = 0.7f),
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = AimobixColors.TextPrimary,
                                fontSize = 12.5.sp,
                            ),
                            cursorBrush = SolidColor(AimobixColors.AmberGold),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    if (loadingApps) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = copy.splitLoadingApps,
                                fontSize = 12.sp,
                                color = AimobixColors.TextSecondary,
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(filteredApps, key = { it.packageName }) { app ->
                                val isExcluded = excludedPackages.contains(app.packageName)
                                AppToggleRow(
                                    app = app,
                                    selected = isExcluded,
                                    onToggle = {
                                        val next = excludedPackages.toMutableSet()
                                        if (isExcluded) next.remove(app.packageName) else next.add(app.packageName)
                                        onUpdateExcludedPackages(next)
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
private fun ModePill(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) AimobixColors.AmberMid else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp, horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) Color.Black else AimobixColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AppToggleRow(
    app: InstalledAppInfo,
    selected: Boolean,
    onToggle: () -> Unit,
) {
    val context = LocalContext.current
    val iconBitmap by produceState<Bitmap?>(initialValue = null, app.packageName) {
        value = withContext(Dispatchers.IO) {
            InstalledAppsRepository.loadIconBitmap(context, app.packageName)
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (selected) Color(0xFF0A241A).copy(alpha = 0.92f)
                else Color(0xFF141826).copy(alpha = 0.88f)
            )
            .border(
                width = if (selected) 1.dp else 0.7.dp,
                color = if (selected) AimobixColors.ConnectedGreen.copy(alpha = 0.6f)
                else Color.White.copy(alpha = 0.12f),
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onToggle)
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.White.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = iconBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = app.label,
                    modifier = Modifier.size(28.dp).clip(RoundedCornerShape(7.dp)),
                )
            } else {
                Text(
                    text = app.label.take(1).uppercase(),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = AimobixColors.AmberGold,
                )
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = app.label,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AimobixColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (app.isIranian) {
                    Text(
                        text = "IR",
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.ConnectedGreen,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(AimobixColors.ConnectedGreen.copy(alpha = 0.16f))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            Text(
                text = app.packageName,
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
                color = AimobixColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(if (selected) AimobixColors.ConnectedGreen else Color.White.copy(alpha = 0.08f))
                .border(
                    width = 1.dp,
                    color = if (selected) AimobixColors.ConnectedGreen else Color.White.copy(alpha = 0.25f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    painter = painterResource(R.drawable.ic_ui_check),
                    contentDescription = null,
                    tint = Color.Black,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}
