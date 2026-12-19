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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import kotlinx.coroutines.delay

/**
 * Secure Proton account manager opened from the signed-in account pill. It lists
 * saved accounts with masked emails, supports switching/adding accounts, and
 * keeps the active account's OpenVPN details masked behind explicit eye toggles.
 */
@Composable
fun ProtonAccountOverlay(
    visible: Boolean,
    protonState: ProtonUiState,
    language: AppLanguage,
    onSelectAccount: (String) -> Unit,
    onAddAccount: () -> Unit,
    onLogout: () -> Unit,
    onDismiss: () -> Unit,
) {
    var exitDelayPassed by remember { mutableStateOf(!visible) }
    LaunchedEffect(visible) {
        if (visible) {
            exitDelayPassed = false
        } else {
            // Keep FLAG_SECURE set until the account sheet's fade-out has completed.
            delay(260L)
            exitDelayPassed = true
        }
    }
    SecureWindowWhile(visible || !exitDelayPassed)
    val isFa = language == AppLanguage.FA
    val clipboard = LocalClipboardManager.current

    var showEmail by remember(visible) { mutableStateOf(false) }
    var revealedAccounts by remember(visible) { mutableStateOf(emptySet<String>()) }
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
                        .verticalScroll(rememberScrollState())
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

                    if (protonState.accounts.isNotEmpty()) {
                        Text(
                            text = if (isFa) "حساب‌های ذخیره‌شده" else "Saved accounts",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextMuted,
                        )
                        protonState.accounts.forEachIndexed { index, account ->
                            val isActive = account.id == protonState.activeAccountId
                            val revealed = account.id in revealedAccounts
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(
                                        if (isActive) AimobixColors.ConnectedGreen.copy(alpha = 0.11f)
                                        else Color.White.copy(alpha = 0.045f),
                                    )
                                    .border(
                                        0.7.dp,
                                        if (isActive) AimobixColors.ConnectedGreen.copy(alpha = 0.34f)
                                        else Color.White.copy(alpha = 0.10f),
                                        RoundedCornerShape(13.dp),
                                    )
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (isActive) {
                                            if (isFa) "حساب ${index + 1} · فعال" else "Account ${index + 1} · Active"
                                        } else {
                                            if (isFa) "حساب ${index + 1}" else "Account ${index + 1}"
                                        },
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (isActive) AimobixColors.ConnectedGreen else AimobixColors.TextSecondary,
                                    )
                                    Text(
                                        text = if (revealed) account.email else maskProtonEmail(account.email),
                                        fontSize = 11.5.sp,
                                        color = AimobixColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(Color.White.copy(alpha = 0.08f))
                                        .clickable {
                                            revealedAccounts = if (revealed) {
                                                revealedAccounts - account.id
                                            } else {
                                                revealedAccounts + account.id
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(if (revealed) "🙈" else "👁", fontSize = 12.sp)
                                }
                                if (!isActive) {
                                    Text(
                                        text = if (isFa) "انتخاب" else "Use",
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = AimobixColors.AmberGold,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(percent = 50))
                                            .background(AimobixColors.AmberGold.copy(alpha = 0.14f))
                                            .clickable { onSelectAccount(account.id) }
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text = if (isFa) {
                                "برای اتصال، حساب فعال استفاده می‌شود. تعویض حساب هنگام اتصال، تونل را قطع می‌کند."
                            } else {
                                "The active account is used for the next connection. Switching accounts disconnects the current tunnel."
                            },
                            fontSize = 10.sp,
                            color = AimobixColors.TextMuted,
                            lineHeight = 14.sp,
                        )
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
                            .clip(RoundedCornerShape(14.dp))
                            .background(AimobixColors.AmberGold.copy(alpha = 0.13f))
                            .border(0.9.dp, AimobixColors.AmberGold.copy(alpha = 0.38f), RoundedCornerShape(14.dp))
                            .clickable(onClick = onAddAccount)
                            .padding(vertical = 11.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (isFa) "افزودن حساب Proton" else "Add another Proton account",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = AimobixColors.AmberGold,
                        )
                    }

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

private fun maskProtonEmail(email: String): String {
    val at = email.indexOf('@')
    if (at <= 0 || at == email.lastIndex) return "••••••••"
    val domain = email.substring(at + 1)
    val domainName = domain.substringBeforeLast('.', domain)
    val suffix = domain.substringAfterLast('.', "")
    val maskedDomain = domainName.take(1) + "••••" + if (suffix.isNotBlank()) ".${suffix}" else ""
    return "${email.substring(0, at).take(1)}••••@$maskedDomain"
}
