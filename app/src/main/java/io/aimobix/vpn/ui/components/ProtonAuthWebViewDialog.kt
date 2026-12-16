package io.aimobix.vpn.ui.components

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.ProtonSession
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean

private const val PROTON_LOGIN_URL = "https://account.protonvpn.com/login"
private const val PROTON_SIGNUP_URL = "https://account.protonvpn.com/signup"
private val AUTH_COOKIE_REGEX = Regex("AUTH-([A-Za-z0-9_\\-]+=*)=([^;\\s]+)")
private val SESSION_ID_REGEX = Regex("Session-Id=([^;\\s]+)")

/**
 * In-app WebView dialog allowing users to sign in or sign up directly inside Aimobix
 * on `account.protonvpn.com`. Automatically detects Proton's `AUTH-<uid>` and `Session-Id`
 * session cookies as soon as authentication succeeds and hands them straight to
 * `ProtonApiClient.syncAccountConfigs` (tokens are NEVER logged!).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ProtonAuthWebViewDialog(
    visible: Boolean,
    language: AppLanguage,
    copy: AimobixCopy,
    onAuthenticated: (ProtonSession) -> Unit,
    onDismiss: () -> Unit,
) {
    val delivered = remember(visible) { AtomicBoolean(false) }
    var activeTab by remember(visible) { mutableIntStateOf(0) } // 0 = login, 1 = signup
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var statusText by remember(visible) { mutableStateOf("") }
    var progress by remember { mutableIntStateOf(0) }

    fun tryExtractSession(): Boolean {
        if (delivered.get()) return true
        val cm = CookieManager.getInstance()
        val combined = listOfNotNull(
            runCatching { cm.getCookie("https://account.protonvpn.com") }.getOrNull(),
            runCatching { cm.getCookie("https://account.proton.me") }.getOrNull(),
        ).joinToString("; ")
        val authMatch = AUTH_COOKIE_REGEX.find(combined) ?: return false
        val uid = authMatch.groupValues[1].trim()
        val token = authMatch.groupValues[2].trim()
        if (uid.isBlank() || token.isBlank()) return false
        val sessionId = SESSION_ID_REGEX.find(combined)?.groupValues?.getOrNull(1).orEmpty().trim()
        if (delivered.compareAndSet(false, true)) {
            AppLog.info(LogCategory.PROTON, "Proton WebView session captured (uid=••••${uid.takeLast(4)})")
            onAuthenticated(
                ProtonSession(
                    uid = uid,
                    authToken = token,
                    sessionId = sessionId,
                    fetchedAtEpochMs = System.currentTimeMillis(),
                )
            )
            return true
        }
        return false
    }

    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        while (!delivered.get()) {
            delay(1_500L)
            if (tryExtractSession()) break
        }
    }

    DisposableEffect(visible) {
        onDispose {
            runCatching { webViewRef?.destroy() }
            webViewRef = null
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(150)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF070911))
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF101322))
                        .border(0.6.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AuthModePill(
                            label = if (language == AppLanguage.FA) "ورود" else "Sign in",
                            selected = activeTab == 0,
                            onClick = {
                                activeTab = 0
                                webViewRef?.loadUrl(PROTON_LOGIN_URL)
                            },
                        )
                        AuthModePill(
                            label = if (language == AppLanguage.FA) "ثبت‌نام" else "Sign up",
                            selected = activeTab == 1,
                            onClick = {
                                activeTab = 1
                                webViewRef?.loadUrl(PROTON_SIGNUP_URL)
                            },
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (language == AppLanguage.FA) "دریافت کانفیگ" else "Fetch",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.Black,
                            modifier = Modifier
                                .clip(RoundedCornerShape(percent = 50))
                                .background(AimobixColors.ConnectedGreen)
                                .clickable {
                                    val found = tryExtractSession()
                                    if (!found) {
                                        statusText = if (language == AppLanguage.FA) {
                                            "ابتدا ورود یا ثبت‌نام را کامل کنید"
                                        } else {
                                            "Complete sign in / sign up first"
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )

                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.12f))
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

                if (progress in 1..99) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress / 100f)
                            .height(2.5.dp)
                            .background(AimobixColors.AmberGold),
                    )
                }

                if (statusText.isNotBlank()) {
                    Text(
                        text = statusText,
                        fontSize = 11.sp,
                        color = AimobixColors.AmberGold,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF1A1624))
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))

                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            webViewRef = this
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)
                            cm.setAcceptThirdPartyCookies(this, true)
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val host = request?.url?.host.orEmpty().lowercase()
                                    // Keep navigation strictly HTTPS inside Proton domains / captcha hosts
                                    return !host.endsWith("proton.me") &&
                                        !host.endsWith("protonvpn.com") &&
                                        !host.endsWith("protonmail.com") &&
                                        !host.endsWith("hcaptcha.com")
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    CookieManager.getInstance().flush()
                                    tryExtractSession()
                                }
                            }
                            loadUrl(if (activeTab == 0) PROTON_LOGIN_URL else PROTON_SIGNUP_URL)
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun AuthModePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = if (selected) Color.Black else AimobixColors.TextSecondary,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) AimobixColors.AmberMid else Color.White.copy(alpha = 0.08f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}
