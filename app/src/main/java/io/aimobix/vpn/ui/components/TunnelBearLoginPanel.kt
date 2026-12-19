package io.aimobix.vpn.ui.components

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.aimobix.vpn.engine.openvpn.TunnelBearAccountSummary
import io.aimobix.vpn.engine.openvpn.TunnelBearApiClient
import io.aimobix.vpn.engine.openvpn.TunnelBearEngine
import io.aimobix.vpn.engine.openvpn.TunnelBearStore
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class TbStatus { IDLE, SAVING, SAVED, ERROR }

/**
 * TunnelBear account card. Credentials are stored locally without contacting the
 * login endpoint; OpenVPN validates them only when the user connects. Accounts
 * are masked by default, can be switched/added, and the sensitive UI is FLAG_SECURE.
 */
@Composable
fun TunnelBearLoginPanel(
    copy: AimobixCopy,
    language: AppLanguage,
    onOpenMethods: () -> Unit,
    onActiveAccountChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { TunnelBearStore(context) }
    val isFa = language == AppLanguage.FA

    var accounts by remember { mutableStateOf(store.accounts()) }
    var activeAccountId by remember { mutableStateOf(store.activeAccountId()) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var status by remember { mutableStateOf(TbStatus.IDLE) }
    var statusMessage by remember { mutableStateOf("") }
    var profileCount by remember { mutableStateOf(store.profiles().size) }
    var downloading by remember { mutableStateOf(false) }
    var showAccountManager by remember { mutableStateOf(false) }
    var showAddOptions by remember { mutableStateOf(accounts.isEmpty()) }
    var showManualForm by remember { mutableStateOf(false) }
    var showRemind by remember { mutableStateOf(false) }
    var pendingBrowserOpen by remember { mutableStateOf(false) }
    var showTbWebLogin by remember { mutableStateOf(false) }
    var revealConfirmAccountId by remember { mutableStateOf<String?>(null) }
    var revealedAccountId by remember { mutableStateOf<String?>(null) }
    var removeConfirmAccountId by remember { mutableStateOf<String?>(null) }

    val activeAccount = accounts.firstOrNull { it.id == activeAccountId } ?: accounts.firstOrNull()
    val hasAccount = activeAccount != null
    val activeIndex = accounts.indexOfFirst { it.id == activeAccount?.id }.let { if (it >= 0) it + 1 else 1 }
    val accountUiSensitive = showAccountManager || showManualForm || showTbWebLogin ||
        showRemind || revealConfirmAccountId != null || removeConfirmAccountId != null || revealedAccountId != null
    SecureWindowWhile(accountUiSensitive)

    LaunchedEffect(Unit) {
        // Profiles are public and shared by accounts. Fetch them once after an account
        // is saved, without probing the website or credentials.
        if (hasAccount && profileCount == 0 && store.downloadedAtMs() == 0L) {
            downloading = true
            runCatching {
                val fresh = TunnelBearApiClient.downloadConfigs()
                store.saveProfiles(fresh)
                profileCount = fresh.size
            }.onFailure {
                statusMessage = it.message ?: if (isFa) "دانلود کانفیگ‌ها ناموفق بود." else "Could not download the OpenVPN profiles."
            }
            downloading = false
        }
    }

    LaunchedEffect(revealedAccountId) {
        if (revealedAccountId != null) {
            delay(15_000L)
            revealedAccountId = null
        }
    }

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    fun refreshAccountState() {
        accounts = store.accounts()
        activeAccountId = store.activeAccountId()
    }

    fun beginAddAccount() {
        email = ""
        password = ""
        status = TbStatus.IDLE
        statusMessage = ""
        showAccountManager = false
        showManualForm = false
        revealedAccountId = null
        showAddOptions = true
    }

    fun saveManualAccount() {
        if (email.isBlank() || password.isBlank() || status == TbStatus.SAVING) return
        status = TbStatus.SAVING
        statusMessage = ""
        val saved = runCatching { store.saveCredentials(email, password) }.getOrElse {
            status = TbStatus.ERROR
            statusMessage = it.message ?: if (isFa) "ذخیره حساب ناموفق بود." else "Could not save the account."
            return
        }
        refreshAccountState()
        activeAccountId = saved.id
        password = ""
        showManualForm = false
        showAddOptions = false
        showAccountManager = false
        revealedAccountId = null
        status = TbStatus.SAVED
        statusMessage = if (isFa) {
            "حساب روی دستگاه ذخیره شد؛ اعتبار آن هنگام اتصال بررسی می‌شود."
        } else {
            "Saved on this device. Credentials will be checked when you connect."
        }
        toast(if (isFa) "حساب ذخیره شد" else "Account saved")
        onActiveAccountChanged()

        scope.launch {
            downloading = true
            runCatching {
                if (store.profiles().isEmpty()) {
                    val fresh = TunnelBearApiClient.downloadConfigs()
                    store.saveProfiles(fresh)
                }
                profileCount = store.profiles().size
                if (profileCount > 0) {
                    io.aimobix.vpn.service.AimobixVpnService.refreshServers(
                        context = context,
                        methodId = TunnelBearEngine.ID,
                        fetchRemote = false,
                    )
                }
            }.onFailure {
                statusMessage = if (isFa) {
                    "حساب ذخیره شد، اما دانلود کانفیگ‌ها ناموفق بود: ${it.message.orEmpty()}"
                } else {
                    "Account saved, but profile download failed: ${it.message.orEmpty()}"
                }
            }
            downloading = false
        }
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
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = when {
                        hasAccount -> if (profileCount > 0) copy.tbConfigsCount.format(profileCount) else copy.tbAccountSaved
                        else -> copy.tbNoConfigsYet
                    },
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (hasAccount) AimobixColors.ConnectedGreen else AimobixColors.AmberGold,
                    textAlign = TextAlign.End,
                )
                if (hasAccount) {
                    TbIconButton(
                        label = if (revealedAccountId == activeAccount?.id) "🙈" else "👁",
                        contentDescription = if (isFa) "نمایش موقت ایمیل" else "Temporarily reveal email",
                        onClick = { revealConfirmAccountId = activeAccount?.id },
                    )
                }
                TbIconButton(
                    label = "☷",
                    contentDescription = if (isFa) "مدیریت حساب‌ها" else "Manage accounts",
                    onClick = { showAccountManager = true },
                )
            }
        }

        if (activeAccount != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.White.copy(alpha = 0.055f))
                    .clickable { showAccountManager = true }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isFa) "حساب $activeIndex" else "Account $activeIndex",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AimobixColors.AmberGold,
                )
                Text(
                    text = if (revealedAccountId == activeAccount.id) activeAccount.email else maskEmail(activeAccount.email),
                    fontSize = 12.sp,
                    color = AimobixColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TbActionButton(
                    label = if (isFa) "مدیریت / افزودن حساب" else "Manage / add accounts",
                    modifier = Modifier.weight(1f),
                    onClick = { showAccountManager = true },
                    accent = Color(0xFFD97706),
                )
            }
        }

        AnimatedVisibility(visible = showAddOptions) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TbActionButton(
                    label = copy.tbBrowserLogin,
                    onClick = { showRemind = true; pendingBrowserOpen = true },
                    accent = Color(0xFFD97706),
                )
                Text(
                    text = copy.tbBrowserLoginHint,
                    fontSize = 10.5.sp,
                    color = AimobixColors.TextSecondary,
                    lineHeight = 15.sp,
                )
                TbActionButton(
                    label = if (isFa) "ایمیل و رمز دستی" else "Enter email and password manually",
                    onClick = { showManualForm = true; showAddOptions = false },
                    accent = Color(0xFF60A5FA),
                )
            }
        }

        AnimatedVisibility(visible = showManualForm) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TbField(
                    value = email,
                    onValueChange = { email = it; status = TbStatus.IDLE; statusMessage = "" },
                    label = copy.tbEmailLabel,
                    keyboardType = KeyboardType.Email,
                )
                TbField(
                    value = password,
                    onValueChange = { password = it; status = TbStatus.IDLE; statusMessage = "" },
                    label = copy.tbPasswordLabel,
                    keyboardType = KeyboardType.Password,
                    isPassword = true,
                )
                Text(
                    text = if (isFa) {
                        "ایمیل و رمز فقط روی دستگاه ذخیره می‌شوند؛ برنامه برای بررسی آن‌ها به سایت درخواست نمی‌فرستد. اعتبار هنگام اتصال سنجیده می‌شود."
                    } else {
                        "Credentials stay on this device. The app does not query the website; OpenVPN checks them when you connect."
                    },
                    fontSize = 10.5.sp,
                    color = AimobixColors.TextSecondary,
                    lineHeight = 15.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TbActionButton(
                        label = when (status) {
                            TbStatus.SAVING -> if (isFa) "در حال ذخیره…" else "Saving…"
                            TbStatus.SAVED -> if (isFa) "ذخیره شد ✓" else "Saved ✓"
                            else -> if (isFa) "ذخیره؛ بررسی هنگام اتصال" else "Save; verify on connect"
                        },
                        enabled = email.isNotBlank() && password.isNotBlank() && status != TbStatus.SAVING,
                        modifier = Modifier.weight(1f),
                        onClick = { saveManualAccount() },
                        accent = if (status == TbStatus.ERROR) Color(0xFFF87171) else AimobixColors.ConnectedGreen,
                    )
                    TbActionButton(
                        label = if (isFa) "لغو" else "Cancel",
                        modifier = Modifier.weight(0.5f),
                        onClick = {
                            showManualForm = false
                            showAddOptions = !hasAccount
                            password = ""
                        },
                        accent = Color(0xFF64748B),
                    )
                }
            }
        }

        if (statusMessage.isNotBlank()) {
            Text(
                text = statusMessage,
                fontSize = 10.5.sp,
                color = if (status == TbStatus.ERROR) Color(0xFFF87171) else AimobixColors.ConnectedGreen,
                lineHeight = 15.sp,
            )
        }

        if (downloading) {
            Text(
                text = if (isFa) "در حال دریافت کانفیگ‌ها…" else "Downloading profiles…",
                fontSize = 10.5.sp,
                color = AimobixColors.AmberGold,
            )
        }
    }

    if (showAccountManager) {
        Dialog(
            onDismissRequest = { showAccountManager = false; revealedAccountId = null },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xFF12141F))
                    .padding(horizontal = 18.dp, vertical = 16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = if (isFa) "حساب‌های TunnelBear" else "TunnelBear accounts",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = AimobixColors.AmberGold,
                )
                if (accounts.isEmpty()) {
                    Text(
                        text = if (isFa) "هنوز حسابی ذخیره نشده است." else "No saved accounts yet.",
                        fontSize = 12.sp,
                        color = AimobixColors.TextSecondary,
                    )
                }
                accounts.forEachIndexed { index, account ->
                    val revealed = revealedAccountId == account.id
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White.copy(alpha = if (account.id == activeAccountId) 0.09f else 0.045f))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (isFa) "حساب ${index + 1}" else "Account ${index + 1}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (account.id == activeAccountId) AimobixColors.ConnectedGreen else AimobixColors.TextPrimary,
                            )
                            TbIconButton(
                                label = if (revealed) "🙈" else "👁",
                                contentDescription = if (isFa) "نمایش موقت" else "Reveal temporarily",
                                onClick = { revealConfirmAccountId = account.id },
                            )
                        }
                        Text(
                            text = if (revealed) account.email else maskEmail(account.email),
                            fontSize = 12.sp,
                            color = AimobixColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TbActionButton(
                                label = if (account.id == activeAccountId) {
                                    if (isFa) "حساب فعال" else "Active"
                                } else {
                                    if (isFa) "انتخاب" else "Use account"
                                },
                                modifier = Modifier.weight(1f),
                                enabled = account.id != activeAccountId,
                                onClick = {
                                    if (store.selectAccount(account.id)) {
                                        val changed = activeAccountId != account.id
                                        refreshAccountState()
                                        showAccountManager = false
                                        revealedAccountId = null
                                        if (changed) onActiveAccountChanged()
                                    }
                                },
                                accent = AimobixColors.ConnectedGreen,
                            )
                            TbActionButton(
                                label = if (isFa) "حذف" else "Remove",
                                modifier = Modifier.weight(0.55f),
                                onClick = { removeConfirmAccountId = account.id },
                                accent = Color(0xFFF87171),
                            )
                        }
                    }
                }
                TbActionButton(
                    label = if (isFa) "+ افزودن حساب" else "+ Add account",
                    onClick = { beginAddAccount() },
                    accent = Color(0xFFD97706),
                )
                TbActionButton(
                    label = if (isFa) "بستن" else "Close",
                    onClick = { showAccountManager = false; revealedAccountId = null },
                    accent = Color(0xFF64748B),
                )
            }
        }
    }

    if (showRemind) {
        TbDialogCard(
            title = copy.tbRemindTitle,
            body = copy.tbRemindBody,
            confirmLabel = copy.tbRemindAck,
            onConfirm = {
                showRemind = false
                if (pendingBrowserOpen) {
                    pendingBrowserOpen = false
                    showAddOptions = false
                    showTbWebLogin = true
                }
            },
            dismissLabel = copy.cancel,
            onDismiss = { showRemind = false; pendingBrowserOpen = false },
        )
    }

    if (showTbWebLogin) {
        TunnelBearWebLoginDialog(
            url = TunnelBearApiClient.SITE_URL,
            copy = copy,
            onContinue = {
                showTbWebLogin = false
                // WebView never reads the password. Ask the user to enter it in the
                // local encrypted form after completing the official sign-in page.
                beginAddAccount()
                showManualForm = true
                showAddOptions = false
            },
            onClose = {
                showTbWebLogin = false
                if (!hasAccount) showAddOptions = true
            },
        )
    }

    if (revealConfirmAccountId != null) {
        val target = accounts.firstOrNull { it.id == revealConfirmAccountId }
        TbDialogCard(
            title = if (isFa) "نمایش موقت ایمیل؟" else "Reveal email temporarily?",
            body = if (isFa) {
                "برای محافظت از حریم خصوصی، نمایش اطلاعات فقط پس از تأیید شما انجام می‌شود و صفحه در این مدت از ضبط صفحه محافظت می‌شود."
            } else {
                "Confirm to reveal this email temporarily. Screen capture is blocked while sensitive account information is open."
            },
            confirmLabel = if (isFa) "نمایش" else "Reveal",
            onConfirm = {
                revealedAccountId = target?.id
                revealConfirmAccountId = null
            },
            dismissLabel = copy.cancel,
            onDismiss = { revealConfirmAccountId = null },
        )
    }

    if (removeConfirmAccountId != null) {
        val targetId = removeConfirmAccountId!!
        TbDialogCard(
            title = if (isFa) "حذف حساب؟" else "Remove account?",
            body = if (isFa) "این حساب از این دستگاه حذف می‌شود. کانفیگ‌های عمومی باقی می‌مانند." else "This account will be removed from this device. Shared public profiles remain cached.",
            confirmLabel = if (isFa) "حذف" else "Remove",
            onConfirm = {
                val oldActive = activeAccountId
                accounts = store.removeAccount(targetId)
                activeAccountId = store.activeAccountId()
                removeConfirmAccountId = null
                revealedAccountId = null
                if (oldActive != activeAccountId) onActiveAccountChanged()
                if (accounts.isEmpty()) showAddOptions = true
            },
            dismissLabel = copy.cancel,
            onDismiss = { removeConfirmAccountId = null },
        )
    }
}

private fun maskEmail(email: String): String {
    val at = email.indexOf('@')
    if (at <= 0 || at == email.lastIndex) return "••••••••"
    val local = email.substring(0, at)
    val domain = email.substring(at + 1)
    val domainName = domain.substringBeforeLast('.', domain)
    val suffix = domain.substringAfterLast('.', "")
    val maskedDomain = domainName.take(1) + "••••" + if (suffix.isNotBlank()) ".${suffix}" else ""
    return "${local.take(1)}••••@$maskedDomain"
}

@Composable
private fun TbActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accent: Color = Color(0xFFD97706),
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(
                Brush.verticalGradient(
                    listOf(
                        accent.copy(alpha = if (enabled) 0.30f else 0.10f),
                        accent.copy(alpha = 0.08f),
                    ),
                ),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) AimobixColors.TextPrimary else AimobixColors.TextSecondary,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TbIconButton(
    label: String,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val buttonDescription = contentDescription
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.07f))
            .clickable(onClick = onClick)
            .semantics { this.contentDescription = buttonDescription }
            .padding(horizontal = 8.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            color = AimobixColors.TextPrimary,
            textAlign = TextAlign.Center,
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
        textStyle = TextStyle(fontSize = 13.sp, color = AimobixColors.TextPrimary),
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
                    Text(text = label, fontSize = 13.sp, color = AimobixColors.TextSecondary)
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
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(Color(0xFF12141F))
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = title, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = AimobixColors.AmberGold)
            Text(text = body, fontSize = 12.5.sp, color = AimobixColors.TextPrimary, lineHeight = 19.sp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            ) {
                TbDialogButton(label = dismissLabel, color = Color.White.copy(alpha = 0.08f), onClick = onDismiss)
                TbDialogButton(label = confirmLabel, color = Color(0xFFD97706).copy(alpha = 0.20f), onClick = onConfirm)
            }
        }
    }
}

@Composable
private fun TbDialogButton(label: String, color: Color, onClick: () -> Unit) {
    Text(
        text = label,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        color = AimobixColors.TextPrimary,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(color)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
    )
}
