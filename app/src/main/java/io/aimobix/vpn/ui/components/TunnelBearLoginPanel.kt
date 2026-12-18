package io.aimobix.vpn.ui.components

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import io.aimobix.vpn.engine.openvpn.TunnelBearApiClient
import io.aimobix.vpn.engine.openvpn.TunnelBearStore
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.launch

private enum class TbStatus { IDLE, CHECKING, SAVED, ERROR }

/**
 * Home-screen TunnelBear tab content: browser sign-in section, in-app
 * email/password section (reachability check → credential verification →
 * save), and config download status.
 *
 * Flow rules implemented here:
 *  - browser button → 100 GB reminder dialog → in-app WebView (never leaves the app)
 *  - save button → site reachability first; filtered → VPN-methods picker or
 *    cancel; reachable → verify credentials against TunnelBear before saving
 */
@Composable
fun TunnelBearLoginPanel(
    copy: AimobixCopy,
    onOpenMethods: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { TunnelBearStore(context) }

    var email by remember { mutableStateOf(store.savedEmail()) }
    var password by remember { mutableStateOf("") }
    var status by remember { mutableStateOf(TbStatus.IDLE) }
    var statusMessage by remember { mutableStateOf("") }
    var profileCount by remember { mutableStateOf(store.profiles().size) }
    var downloading by remember { mutableStateOf(false) }
    var showRemind by remember { mutableStateOf(false) }
    var showBlocked by remember { mutableStateOf(false) }
    var pendingBrowserOpen by remember { mutableStateOf(false) }
    var showTbWebLogin by remember { mutableStateOf(false) }

    val hasAccount = store.hasCredentials()

    LaunchedEffect(Unit) {
        // Configs are only fetched once the account is saved — before
        // registration the method must show NO configs at all.
        if (hasAccount && profileCount == 0 && store.downloadedAtMs() == 0L) {
            downloading = true
            runCatching {
                val fresh = TunnelBearApiClient.downloadConfigs()
                store.saveProfiles(fresh)
                profileCount = fresh.size
            }
            downloading = false
        }
    }

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .glassSurface(
                shape = RoundedCornerShape(26.dp),
                topAlpha = 0.16f,
                bottomAlpha = 0.05f,
                borderTopAlpha = 0.34f,
                borderBottomAlpha = 0.12f,
                accentTint = Color(0xFFD97706),
                borderWidth = 1.dp,
                tintColor = Color(0xFF171307),
                tintAlpha = 0.60f,
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = copy.tbPanelTitle,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.TextPrimary,
            )
            Text(
                text = when {
                    hasAccount -> "● ${copy.tbAccountSaved}"
                    hasAccount && profileCount > 0 -> "● ${copy.tbConfigsCount.format(profileCount)}"
                    else -> "● ${copy.tbNoConfigsYet}"
                },
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = when {
                    hasAccount -> AimobixColors.ConnectedGreen
                    hasAccount && profileCount > 0 -> Color(0xFF93C5FD)
                    else -> AimobixColors.AmberGold
                },
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f),
            )
        }

        // ---- Section 1: browser sign-in / registration ------------------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(percent = 50))
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color(0xFFD97706).copy(alpha = 0.30f),
                            Color(0xFFD97706).copy(alpha = 0.10f),
                        ),
                    ),
                )
                .clickable {
                    pendingBrowserOpen = true
                    showRemind = true
                }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = copy.tbBrowserLogin,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = AimobixColors.TextPrimary,
            )
        }
        Text(
            text = copy.tbBrowserLoginHint,
            fontSize = 10.5.sp,
            color = AimobixColors.TextSecondary,
            lineHeight = 15.sp,
        )

        // ---- Section 2: in-app email + password -------------------------
        TbField(
            value = email,
            onValueChange = {
                email = it
                if (status == TbStatus.ERROR || status == TbStatus.SAVED) status = TbStatus.IDLE
            },
            label = copy.tbEmailLabel,
            keyboardType = KeyboardType.Email,
        )
        TbField(
            value = password,
            onValueChange = {
                password = it
                if (status == TbStatus.ERROR || status == TbStatus.SAVED) status = TbStatus.IDLE
            },
            label = copy.tbPasswordLabel,
            keyboardType = KeyboardType.Password,
            isPassword = true,
        )

        val buttonEnabled = status != TbStatus.CHECKING && email.isNotBlank() && password.isNotBlank()
        val buttonAccent = when (status) {
            TbStatus.SAVED -> AimobixColors.ConnectedGreen
            TbStatus.ERROR -> Color(0xFFF87171)
            else -> Color(0xFFD97706)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(percent = 50))
                .background(
                    Brush.verticalGradient(
                        listOf(
                            buttonAccent.copy(alpha = if (buttonEnabled) 0.34f else 0.14f),
                            buttonAccent.copy(alpha = 0.10f),
                        ),
                    ),
                )
                .clickable(enabled = buttonEnabled) {
                    // 1) Reachability of the TunnelBear site BEFORE any login call.
                    status = TbStatus.CHECKING
                    statusMessage = ""
                    scope.launch {
                        val reachable = TunnelBearApiClient.isSiteReachable() ==
                            TunnelBearApiClient.Reachability.REACHABLE
                        if (!reachable) {
                            status = TbStatus.IDLE
                            showBlocked = true
                            return@launch
                        }
                        // 2) Verify the credentials against TunnelBear, then store.
                        when (TunnelBearApiClient.verifyCredentials(email, password)) {
                            TunnelBearApiClient.CredentialResult.VALID -> {
                                store.saveCredentials(email, password)
                                status = TbStatus.SAVED
                                statusMessage = copy.tbAccountSaved
                                toast(copy.tbAccountSaved)
                                // Account saved → fetch the official bundle right away
                                // so Connect and the configs sheet work immediately.
                                runCatching {
                                    val fresh = TunnelBearApiClient.downloadConfigs()
                                    store.saveProfiles(fresh)
                                    profileCount = fresh.size
                                }
                                runCatching {
                                    io.aimobix.vpn.service.AimobixVpnService.refreshServers(
                                        context = context,
                                        methodId = io.aimobix.vpn.engine.openvpn.TunnelBearEngine.ID,
                                        fetchRemote = false,
                                    )
                                }
                            }
                            TunnelBearApiClient.CredentialResult.INVALID -> {
                                status = TbStatus.ERROR
                                statusMessage = copy.tbInvalidCreds
                            }
                            TunnelBearApiClient.CredentialResult.TWO_FACTOR -> {
                                status = TbStatus.ERROR
                                statusMessage = copy.tbTwoFactor
                            }
                            TunnelBearApiClient.CredentialResult.UNKNOWN -> {
                                status = TbStatus.ERROR
                                statusMessage = copy.tbVerifyUnknown
                            }
                        }
                    }
                }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when (status) {
                    TbStatus.CHECKING -> copy.tbChecking
                    TbStatus.SAVED -> copy.tbAccountSaved
                    else -> copy.tbSignInSave
                },
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (buttonEnabled) AimobixColors.TextPrimary else AimobixColors.TextSecondary,
            )
        }

        if (statusMessage.isNotBlank()) {
            Text(
                text = statusMessage,
                fontSize = 11.sp,
                color = if (status == TbStatus.SAVED) AimobixColors.ConnectedGreen
                else Color(0xFFF87171),
                lineHeight = 16.sp,
            )
        }

        // ---- configs status row ------------------------------------------
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when {
                    !hasAccount -> copy.tbNoConfigsYet
                    profileCount > 0 -> copy.tbConfigsCount.format(profileCount)
                    downloading -> copy.tbChecking
                    else -> copy.tbNoConfigsYet
                },
                fontSize = 11.sp,
                color = AimobixColors.TextSecondary,
            )
            if (hasAccount && (profileCount == 0 || downloading)) {
                Text(
                    text = copy.tbDownloadConfigs,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (downloading) AimobixColors.AmberGold else Color(0xFF93C5FD),
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .clickable(enabled = !downloading) {
                            downloading = true
                            scope.launch {
                                runCatching {
                                    val fresh = TunnelBearApiClient.downloadConfigs()
                                    store.saveProfiles(fresh)
                                    profileCount = fresh.size
                                    toast(copy.tbConfigsCount.format(fresh.size))
                                }.onFailure {
                                    toast(it.message ?: copy.tbVerifyUnknown)
                                }
                                downloading = false
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }

    // ---- 100 GB reminder, shown before opening the browser --------------
    if (showRemind) {
        TbDialogCard(
            title = copy.tbRemindTitle,
            body = copy.tbRemindBody,
            confirmLabel = copy.tbRemindAck,
            onConfirm = {
                showRemind = false
                if (pendingBrowserOpen) {
                    pendingBrowserOpen = false
                    // Open the web sign-in INSIDE the app (in-app WebView) —
                    // never bounce the user out to the external browser.
                    showTbWebLogin = true
                }
            },
            dismissLabel = copy.cancel,
            onDismiss = {
                showRemind = false
                pendingBrowserOpen = false
            },
        )
    }

    // ---- filtered-site reminder → VPN methods picker or cancel ----------
    if (showBlocked) {
        TbDialogCard(
            title = copy.tbBlockedTitle,
            body = copy.tbBlockedBody,
            confirmLabel = copy.tbChooseMethod,
            onConfirm = {
                showBlocked = false
                onOpenMethods()
            },
            dismissLabel = copy.cancel,
            onDismiss = { showBlocked = false },
        )
    }

    // ---- in-app web sign-in: the TunnelBear site opens INSIDE the app -----
    if (showTbWebLogin) {
        TunnelBearWebLoginDialog(
            url = TunnelBearApiClient.SITE_URL,
            copy = copy,
            onContinue = { showTbWebLogin = false },
            onClose = { showTbWebLogin = false },
        )
    }
}

@Composable
private fun TbField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    keyboardType: KeyboardType,
    isPassword: Boolean = false,
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
        textStyle = TextStyle(
            fontSize = 13.sp,
            color = AimobixColors.TextPrimary,
        ),
        cursorBrush = SolidColor(AimobixColors.AmberGold),
        decorationBox = { inner ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.White.copy(alpha = 0.06f))
                    .padding(horizontal = 14.dp, vertical = 11.dp),
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = label,
                        fontSize = 13.sp,
                        color = AimobixColors.TextSecondary,
                    )
                }
                inner()
            }
        },
    )
}

@Composable
private fun TbDialogCard(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    dismissLabel: String,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(Color(0xFF12141F))
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = AimobixColors.AmberGold,
            )
            Text(
                text = body,
                fontSize = 12.5.sp,
                color = AimobixColors.TextPrimary,
                lineHeight = 19.sp,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            ) {
                Text(
                    text = dismissLabel,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AimobixColors.TextSecondary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
                Text(
                    text = confirmLabel,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = AimobixColors.AmberGold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .clickable(onClick = onConfirm)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
    }
}
