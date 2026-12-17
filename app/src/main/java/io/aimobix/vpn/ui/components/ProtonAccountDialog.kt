package io.aimobix.vpn.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.proton.ProtonUiState
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.ui.theme.AimobixColors

/**
 * Clean, crash-free account sheet opened when tapping the logged-in Proton account pill.
 * NEVER re-opens the WebView or re-adds configs!
 * Shows ONLY: Email, OpenVPN Username, OpenVPN Password (ALL masked by default behind eye toggles)
 * plus a Sign Out button.
 */
@Composable
fun ProtonAccountOverlay(
    visible: Boolean,
    protonState: ProtonUiState,
    language: AppLanguage,
    onLogout: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isFa = language == AppLanguage.FA
    val clipboard = LocalClipboardManager.current

    var showEmail by remember(visible) { mutableStateOf(false) }
    var showUsername by remember(visible) { mutableStateOf(false) }
    var showPassword by remember(visible) { mutableStateOf(false) }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.zIndex(72f),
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
            contentAlignment = Alignment.Center,
        ) {
            AnimatedVisibility(
                visible = visible,
                enter = scaleIn(initialScale = 0.92f) + fadeIn(),
                exit = scaleOut(targetScale = 0.94f) + fadeOut(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp)
                        .glassSurface(
                            shape = RoundedCornerShape(26.dp),
                            topAlpha = 0.18f,
                            bottomAlpha = 0.08f,
                            borderTopAlpha = 0.44f,
                            borderBottomAlpha = 0.16f,
                            accentTint = AimobixColors.ConnectedGreen,
                            borderWidth = 1.dp,
                            tintColor = Color(0xFF0E1118),
                            tintAlpha = 0.94f,
                        )
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(AimobixColors.ConnectedGreen.copy(alpha = 0.18f))
                                    .border(0.8.dp, AimobixColors.ConnectedGreen.copy(alpha = 0.45f), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_vpn_notification),
                                    contentDescription = null,
                                    tint = AimobixColors.ConnectedGreen,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            Text(
                                text = if (isFa) "حساب Proton VPN" else "Proton VPN Account",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                color = AimobixColors.TextPrimary,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.08f))
                                .clickable(onClick = onDismiss),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("✕", fontSize = 13.sp, color = AimobixColors.TextSecondary)
                        }
                    }

                    val emailVal = protonState.accountEmail.ifBlank { "—" }
                    val userVal = protonState.openVpnUsername.ifBlank { "—" }
                    val passVal = protonState.openVpnPassword.ifBlank { "—" }

                    MaskedSecretRow(
                        label = if (isFa) "ایمیل حساب" else "Email",
                        value = emailVal,
                        revealed = showEmail,
                        copyAvailable = protonState.accountEmail.isNotBlank(),
                        onToggle = { showEmail = !showEmail },
                        onCopy = { clipboard.setText(AnnotatedString(protonState.accountEmail)) },
                    )
                    MaskedSecretRow(
                        label = if (isFa) "نام کاربری OpenVPN" else "OpenVPN Username",
                        value = userVal,
                        revealed = showUsername,
                        copyAvailable = protonState.openVpnUsername.isNotBlank(),
                        onToggle = { showUsername = !showUsername },
                        onCopy = { clipboard.setText(AnnotatedString(protonState.openVpnUsername)) },
                    )
                    MaskedSecretRow(
                        label = if (isFa) "رمز عبور OpenVPN" else "OpenVPN Password",
                        value = passVal,
                        revealed = showPassword,
                        copyAvailable = protonState.openVpnPassword.isNotBlank(),
                        onToggle = { showPassword = !showPassword },
                        onCopy = { clipboard.setText(AnnotatedString(protonState.openVpnPassword)) },
                    )
                    Text(
                        text = if (isFa) {
                            "این مقادیر بدون هیچ تغییری مستقیماً از پاسخ رسمی سرور Proton دریافت شده‌اند."
                        } else {
                            "Values shown verbatim from Proton's official server response — never altered."
                        },
                        fontSize = 10.5.sp,
                        color = AimobixColors.TextMuted,
                        lineHeight = 14.sp,
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(AimobixColors.ErrorRed.copy(alpha = 0.16f))
                            .border(0.9.dp, AimobixColors.ErrorRed.copy(alpha = 0.48f), RoundedCornerShape(14.dp))
                            .clickable(onClick = onLogout)
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (isFa) "خروج از حساب" else "Sign Out",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = AimobixColors.ErrorRed,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MaskedSecretRow(
    label: String,
    value: String,
    revealed: Boolean,
    copyAvailable: Boolean,
    onToggle: () -> Unit,
    onCopy: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White.copy(alpha = 0.05f))
            .border(0.7.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            color = AimobixColors.TextMuted,
            fontWeight = FontWeight.Medium,
        )
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (revealed) value else "••••••••••••",
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = if (revealed) AimobixColors.TextPrimary else AimobixColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(
                            if (revealed) AimobixColors.AmberGold.copy(alpha = 0.18f)
                            else Color.White.copy(alpha = 0.08f)
                        )
                        .clickable(onClick = onToggle),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (revealed) "🙈" else "👁",
                        fontSize = 13.sp,
                    )
                }
                if (copyAvailable) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.08f))
                            .clickable(onClick = onCopy),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("⧉", fontSize = 13.sp, color = AimobixColors.TextPrimary)
                    }
                }
            }
        }
    }
}
