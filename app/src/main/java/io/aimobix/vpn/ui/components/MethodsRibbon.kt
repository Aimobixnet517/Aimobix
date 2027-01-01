package io.aimobix.vpn.ui.components

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState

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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.aimobix.vpn.R
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.EngineManifest
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.launch

/** Method chooser with the last actual web probe for each tunnel in this process. */
@Composable
fun MethodsRibbon(
    visible: Boolean,
    methods: List<VpnMethodDescriptor>,
    selectedMethodId: String,
    @Suppress("UNUSED_PARAMETER") manifest: EngineManifest,
    @Suppress("UNUSED_PARAMETER") coreBundled: Boolean,
    language: AppLanguage,
    copy: AimobixCopy,
    onSelectMethod: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val runtime by io.aimobix.vpn.service.VpnStateBus.state.collectAsState()
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dragOffsetY = remember { Animatable(0f) }
    val dismissThresholdPx = with(density) { 100.dp.toPx() }

    LaunchedEffect(visible) {
        if (visible) dragOffsetY.snapTo(0f)
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(180)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f))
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
            initialOffsetY = { it / 2 },
            animationSpec = spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMediumLow),
        ) + androidx.compose.animation.scaleIn(
            initialScale = 0.80f,
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1.0f),
            animationSpec = spring(dampingRatio = 0.66f, stiffness = Spring.StiffnessMediumLow),
        ) + fadeIn(tween(220)),
        exit = slideOutVertically(
            targetOffsetY = { it / 2 },
            animationSpec = tween(190),
        ) + androidx.compose.animation.scaleOut(
            targetScale = 0.84f,
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1.0f),
            animationSpec = tween(170),
        ) + fadeOut(tween(150)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 14.dp, bottom = 104.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        translationY = dragOffsetY.value.coerceAtLeast(0f)
                    }
                    .glassSurface(
                        shape = RoundedCornerShape(30.dp),
                        topAlpha = 0.14f,
                        bottomAlpha = 0.05f,
                        borderTopAlpha = 0.40f,
                        borderBottomAlpha = 0.12f,
                        accentTint = AimobixColors.AmberMid,
                        borderWidth = 1.dp,
                        tintColor = Color(0xFF0D0F1B),
                        tintAlpha = 0.94f,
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
                                            animationSpec = spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMedium),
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
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 14.dp)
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
                    Text(
                        text = copy.methodsTitle,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.TextPrimary,
                    )
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.09f))
                            .border(0.8.dp, Color.White.copy(alpha = 0.20f), CircleShape)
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
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    methods.forEach { method ->
                        val isSelected = method.id == selectedMethodId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .glassSurface(
                                    shape = RoundedCornerShape(22.dp),
                                    topAlpha = if (isSelected) 0.20f else 0.11f,
                                    bottomAlpha = if (isSelected) 0.09f else 0.04f,
                                    borderTopAlpha = if (isSelected) 0.50f else 0.22f,
                                    borderBottomAlpha = 0.10f,
                                    accentTint = if (isSelected) AimobixColors.AmberGold else Color(0xFF9AC5FF),
                                    borderWidth = if (isSelected) 1.2.dp else 0.9.dp,
                                    tintColor = if (isSelected) Color(0xFF281606) else Color(0xFF141726),
                                    tintAlpha = 0.62f,
                                )
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelectMethod(method.id)
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                when (method.id) {
            "tor" -> Text("🧅", fontSize = 27.sp)
            "googlescript" -> GoogleScriptGlassBadge(size = 40.dp)
            "proton" -> ProtonGlassBadge(size = 40.dp)
            "mozilla" -> MozillaGlassBadge(size = 40.dp)
            else -> LanternGlassBadge(size = 40.dp)
        }
                                Column {
                                    Text(
                                        text = method.localizedName(language),
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = AimobixColors.TextPrimary,
                                    )
                                    val sample = runtime.methodLatency[method.id]
                                    val fa = language == AppLanguage.FA
                                    val measuring = runtime.activeMethodId == method.id &&
                                        runtime.isActiveOrTransitioning && runtime.lastPingMs == 0L
                                    val label = when {
                                        measuring -> if (fa) "در حال سنجش…" else "Measuring…"
                                        sample == null -> if (fa) "هنوز سنجیده نشده" else "Not measured yet"
                                        else -> {
                                            val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                                                .format(java.util.Date(sample.measuredAt))
                                            val result = if (sample.millis > 0) "${sample.millis} ms"
                                                else if (fa) "بدون پاسخ" else "No response"
                                            if (fa) "آخرین تست $clock · $result" else "Last test $clock · $result"
                                        }
                                    }
                                    Text(label, fontSize = 11.sp, color = AimobixColors.TextSecondary)
                                }
                            }

                            if (isSelected) {
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .background(AimobixColors.AmberMid),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_ui_check),
                                        contentDescription = copy.active,
                                        tint = Color.Black,
                                        modifier = Modifier.size(15.dp),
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
