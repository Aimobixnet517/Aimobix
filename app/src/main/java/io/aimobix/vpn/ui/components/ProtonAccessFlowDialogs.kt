package io.aimobix.vpn.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors

enum class ProtonAccessStep {
    IDLE,
    CHECKING,
    UNREACHABLE_PROMPT,
    PICK_METHOD,
    CONNECTING_METHOD,
    VERIFYING_DATA,
    STILL_UNREACHABLE,
}

/**
 * Glass modals driving the guided Proton VPN access flow:
 *  1. Tests real internet reachability to Proton (`CHECKING`).
 *  2. If unreachable, asks: "Your internet can't reach Proton. Turn on an in-app VPN method?"
 *  3. If Yes -> displays available in-app methods (`PICK_METHOD`).
 *  4. Auto-connects selected method (`CONNECTING_METHOD`) -> tests live data flow (`VERIFYING_DATA`).
 *  5. If data passes & Proton responds -> opens full-screen Proton WebView automatically!
 */
@Composable
fun ProtonAccessFlowOverlay(
    step: ProtonAccessStep,
    availableMethods: List<VpnMethodDescriptor>,
    language: AppLanguage,
    errorDetail: String,
    copy: AimobixCopy,
    onConfirmTurnOnMethod: () -> Unit,
    onSelectMethod: (String) -> Unit,
    onRetryVerify: () -> Unit,
    onOpenBrowser: () -> Unit,
    onCancel: () -> Unit,
) {
    if (step == ProtonAccessStep.IDLE) return

    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(85f)
            .background(Color.Black.copy(alpha = 0.72f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { if (step != ProtonAccessStep.CONNECTING_METHOD) onCancel() },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .glassSurface(
                    shape = RoundedCornerShape(28.dp),
                    topAlpha = 0.16f,
                    bottomAlpha = 0.05f,
                    borderTopAlpha = 0.42f,
                    borderBottomAlpha = 0.12f,
                    accentTint = when (step) {
                        ProtonAccessStep.UNREACHABLE_PROMPT, ProtonAccessStep.STILL_UNREACHABLE -> AimobixColors.AmberGold
                        else -> AimobixColors.ConnectedGreen
                    },
                    borderWidth = 1.1.dp,
                    tintColor = Color(0xFF101322),
                    tintAlpha = 0.96f,
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            when (step) {
                ProtonAccessStep.CHECKING -> {
                    CircularProgressIndicator(
                        color = AimobixColors.AmberGold,
                        strokeWidth = 2.6.dp,
                        modifier = Modifier.size(30.dp),
                    )
                    Text(
                        text = copy.protonCheckingAccess,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.TextPrimary,
                        textAlign = TextAlign.Center,
                    )
                }

                ProtonAccessStep.UNREACHABLE_PROMPT -> {
                    Text(
                        text = copy.protonUnreachableTitle,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.AmberGold,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = copy.protonUnreachableBody,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = AimobixColors.TextPrimary,
                        textAlign = TextAlign.Center,
                    )
                    if (errorDetail.isNotBlank()) {
                        Text(
                            text = errorDetail,
                            fontSize = 10.sp,
                            color = AimobixColors.TextSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = copy.cancel,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextSecondary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(percent = 50))
                                .background(Color.White.copy(alpha = 0.08f))
                                .clickable(onClick = onCancel)
                                .padding(vertical = 10.dp),
                        )
                        Text(
                            text = copy.protonUnreachableYes,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .weight(1.3f)
                                .clip(RoundedCornerShape(percent = 50))
                                .background(AimobixColors.ConnectedGreen)
                                .clickable(onClick = onConfirmTurnOnMethod)
                                .padding(vertical = 10.dp),
                        )
                    }
                }

                ProtonAccessStep.PICK_METHOD -> {
                    Text(
                        text = copy.protonPickMethodTitle,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = AimobixColors.TextPrimary,
                        textAlign = TextAlign.Center,
                    )
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        availableMethods.forEach { method ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(AimobixColors.ConnectedGreen.copy(alpha = 0.14f))
                                    .border(0.8.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                                    .clickable { onSelectMethod(method.id) }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = method.localizedName(language),
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = AimobixColors.TextPrimary,
                                )
                                Text(
                                    text = method.engineTag,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AimobixColors.ConnectedGreen,
                                )
                            }
                        }
                    }
                    Text(
                        text = copy.cancel,
                        fontSize = 12.sp,
                        color = AimobixColors.TextSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(Color.White.copy(alpha = 0.08f))
                            .clickable(onClick = onCancel)
                            .padding(horizontal = 20.dp, vertical = 8.dp),
                    )
                }

                ProtonAccessStep.CONNECTING_METHOD -> {
                    CircularProgressIndicator(
                        color = AimobixColors.ConnectedGreen,
                        strokeWidth = 2.6.dp,
                        modifier = Modifier.size(30.dp),
                    )
                    Text(
                        text = copy.protonConnectingMethod,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.TextPrimary,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = copy.cancel,
                        fontSize = 11.5.sp,
                        color = AimobixColors.TextSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(Color.White.copy(alpha = 0.08f))
                            .clickable(onClick = onCancel)
                            .padding(horizontal = 18.dp, vertical = 7.dp),
                    )
                }

                ProtonAccessStep.VERIFYING_DATA -> {
                    CircularProgressIndicator(
                        color = AimobixColors.AmberGold,
                        strokeWidth = 2.6.dp,
                        modifier = Modifier.size(30.dp),
                    )
                    Text(
                        text = copy.protonVerifyingData,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.TextPrimary,
                        textAlign = TextAlign.Center,
                    )
                }

                ProtonAccessStep.STILL_UNREACHABLE -> {
                    Text(
                        text = copy.protonStillUnreachable,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = AimobixColors.TextPrimary,
                        textAlign = TextAlign.Center,
                    )
                    if (errorDetail.isNotBlank()) {
                        Text(
                            text = errorDetail,
                            fontSize = 10.sp,
                            color = AimobixColors.TextSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = copy.protonWebReload,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(percent = 50))
                                .background(AimobixColors.AmberGold)
                                .clickable(onClick = onRetryVerify)
                                .padding(vertical = 9.dp),
                        )
                        Text(
                            text = copy.protonWebBrowser,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextPrimary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(percent = 50))
                                .background(Color.White.copy(alpha = 0.14f))
                                .clickable(onClick = onOpenBrowser)
                                .padding(vertical = 9.dp),
                        )
                    }
                    Text(
                        text = copy.close,
                        fontSize = 11.5.sp,
                        color = AimobixColors.TextSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .clickable(onClick = onCancel)
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }

                ProtonAccessStep.IDLE -> Unit
            }
        }
    }
}
