package io.aimobix.vpn.ui.components

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.ProtonApiClient
import io.aimobix.vpn.engine.ProtonConfigBuilder
import io.aimobix.vpn.engine.ProtonSession
import io.aimobix.vpn.engine.ProtonStore
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ProtonSettings
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.ui.strings.AimobixCopy
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val PROTON_LOGIN_URL = "https://account.protonvpn.com/login"
private const val PROTON_SIGNUP_URL = "https://account.protonvpn.com/signup"
private const val PROTON_DOWNLOADS_URL = "https://account.protonvpn.com/downloads"
private val AUTH_COOKIE_REGEX = Regex("AUTH-([A-Za-z0-9_\\-]+=*)=([^;\\s]+)")
private val SESSION_ID_REGEX = Regex("Session-Id=([^;\\s]+)")

/**
 * Full-screen dark-themed Proton VPN WebView login/signup & `/downloads` auto-extractor:
 *  - Fixes blank white screen: dark canvas, stripped `; wv` User-Agent, HTTPS all-host navigation,
 *    error/SSL/render-gone recovery card, 14s load timeout notice, Reload & Open in Browser fallback.
 *  - Fixes trapped exit: real Compose `Dialog` + `BackHandler` + unmistakable `Close` button.
 *  - On login/signup completion (`AUTH-<uid>` cookie detected), automatically navigates to
 *    `https://account.protonvpn.com/downloads` and runs a same-origin chunked JS extraction pulling
 *    ALL WireGuard, OpenVPN UDP & OpenVPN TCP configs across ALL countries + OpenVPN credentials
 *    + live Proton CA/TLS-crypt certs + WireGuard certificate registration.
 *  - Also intercepts manual `.conf` / `.ovpn` downloads via `DownloadListener`.
 */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
fun ProtonAuthWebViewDialog(
    visible: Boolean,
    language: AppLanguage,
    protonSettings: ProtonSettings,
    copy: AimobixCopy,
    onSyncCompleted: (ProtonSession, ProtonApiClient.SyncResult) -> Unit,
    onConfigImported: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val syncStarted = remember { AtomicBoolean(false) }
    val logicalsChunks = remember { StringBuilder(262_144) }
    val downloadClient = remember {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    var activeTab by remember { mutableIntStateOf(0) } // 0=login, 1=signup, 2=downloads
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember { mutableStateOf(PROTON_LOGIN_URL) }
    var progress by remember { mutableIntStateOf(0) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var loadedAnyPage by remember { mutableStateOf(false) }
    var capturedSession by remember { mutableStateOf<ProtonSession?>(null) }
    var syncing by remember { mutableStateOf(false) }
    var syncDoneResult by remember { mutableStateOf<ProtonApiClient.SyncResult?>(null) }
    var statusBanner by remember { mutableStateOf("") }

    fun readCookieSession(): ProtonSession? {
        val cm = CookieManager.getInstance()
        val combined = listOfNotNull(
            runCatching { cm.getCookie("https://account.protonvpn.com") }.getOrNull(),
            runCatching { cm.getCookie("https://account.proton.me") }.getOrNull(),
        ).joinToString("; ")
        val authMatch = AUTH_COOKIE_REGEX.find(combined) ?: return null
        val uid = authMatch.groupValues[1].trim()
        val token = authMatch.groupValues[2].trim()
        if (uid.isBlank() || token.isBlank()) return null
        val sessionId = SESSION_ID_REGEX.find(combined)?.groupValues?.getOrNull(1).orEmpty().trim()
        val base = ProtonStore.getSession()
        val merged = if (base.uid == uid && base.hasKeyPair) {
            base.copy(authToken = token, sessionId = sessionId, fetchedAtEpochMs = System.currentTimeMillis())
        } else {
            ProtonApiClient.ensureKeyPair(
                ProtonSession(
                    uid = uid,
                    authToken = token,
                    sessionId = sessionId,
                    fetchedAtEpochMs = System.currentTimeMillis(),
                )
            )
        }
        return merged
    }

    fun triggerInPageExtraction(webView: WebView, session: ProtonSession) {
        if (!syncStarted.compareAndSet(false, true)) return
        syncing = true
        statusBanner = copy.protonWebSyncing
        ProtonStore.saveSession(session)
        AppLog.info(LogCategory.PROTON, "Authenticated (uid=••••${session.uid.takeLast(4)}); extracting from /downloads…")

        val uidEsc = JSONObject.quote(session.uid)
        val pubKeyEsc = JSONObject.quote(session.clientPublicKey)
        val netShield = protonSettings.netShieldLevel.coerceIn(0, 2)
        val modNat = protonSettings.moderateNat
        val accel = protonSettings.vpnAccelerator
        val fullVer = JSONObject.quote(ProtonSession.FULL_LIST_APP_VERSION)
        val fallbackVer = JSONObject.quote(ProtonSession.DEFAULT_WEB_APP_VERSION)

        // Chunked same-origin fetch straight from account.protonvpn.com/downloads!
        val js = """
            (async () => {
              const bridge = window.AimobixProtonBridge;
              if (!bridge) return;
              const uid = $uidEsc;
              const pubKey = $pubKeyEsc;
              const verMeta = (document.body ? document.body.innerText : '').match(/Version\s+(5\.\d+\.\d+\.\d+)/);
              const webVer = verMeta ? ('web-vpn-settings@' + verMeta[1]) : $fallbackVer;
              const baseHeaders = (ver) => ({
                'Accept': 'application/vnd.protonmail.v1+json',
                'x-pm-appversion': ver,
                'x-pm-uid': uid
              });
              try {
                // 1. Register WireGuard persistent certificate
                let certJson = '';
                try {
                  const cr = await fetch('/api/vpn/v1/certificate', {
                    method: 'POST',
                    credentials: 'include',
                    headers: Object.assign({'Content-Type': 'application/json'}, baseHeaders(webVer)),
                    body: JSON.stringify({
                      ClientPublicKey: pubKey,
                      Mode: 'persistent',
                      DeviceName: 'Aimobix-Android',
                      Features: { NetShieldLevel: $netShield, RandomNAT: $modNat, SafeMode: false, SplitTCP: $accel }
                    })
                  });
                  if (cr.ok) certJson = await cr.text();
                } catch (e) {}

                // 2. Fetch OpenVPN username/password from /api/vpn/v2 (fallback v1)
                let vpnInfoJson = '';
                for (const ep of ['/api/vpn/v2', '/api/vpn/v1']) {
                  try {
                    const vr = await fetch(ep, { credentials: 'include', headers: baseHeaders(webVer) });
                    if (vr.ok) {
                      const t = await vr.text();
                      if (t.includes('"VPN"')) { vpnInfoJson = t; break; }
                    }
                  } catch (e) {}
                }

                // 3. Fetch COMPLETE server list across ALL countries (linux-vpn returns full list!)
                let logicalsText = '';
                let usedVer = webVer;
                const attempts = [
                  ['/api/vpn/v1/logicals?SecureCoreFilter=all', $fullVer],
                  ['/api/vpn/v1/logicals?SecureCoreFilter=all', webVer],
                  ['/api/vpn/logicals', webVer]
                ];
                for (const [u, v] of attempts) {
                  try {
                    const lr = await fetch(u, { credentials: 'include', headers: baseHeaders(v) });
                    if (lr.ok) {
                      const t = await lr.text();
                      if (t.includes('LogicalServers')) { logicalsText = t; usedVer = v; break; }
                    }
                  } catch (e) {}
                }
                if (!logicalsText) {
                  bridge.onSyncError('EMPTY_LOGICALS');
                  return;
                }

                // 4. Fetch ONE real .ovpn config from /api/vpn/config to get live 2026 CA & tls-crypt certs
                let sampleOvpn = '';
                let sampleId = '';
                let sampleCC = 'NL';
                try {
                  const idMatch = logicalsText.match(/"ID"\s*:\s*"([^"]+)"/);
                  if (idMatch) sampleId = idMatch[1];
                  const ccMatch = logicalsText.match(/"ExitCountry"\s*:\s*"([A-Z]{2})"/);
                  if (ccMatch) sampleCC = ccMatch[1];
                } catch (e) {}
                const ovpnAttempts = [];
                if (sampleId) ovpnAttempts.push('/api/vpn/config?Platform=Android&LogicalID=' + encodeURIComponent(sampleId) + '&Protocol=udp');
                ovpnAttempts.push('/api/vpn/config?Country=' + encodeURIComponent(sampleCC) + '&Platform=Linux&Protocol=udp');
                ovpnAttempts.push('/api/vpn/config?Country=NL&Platform=Linux&Protocol=udp');
                for (const ou of ovpnAttempts) {
                  try {
                    const or = await fetch(ou, { credentials: 'include', headers: baseHeaders(webVer) });
                    if (or.ok) {
                      const t = await or.text();
                      if (t.includes('<ca>') || t.includes('BEGIN CERTIFICATE')) { sampleOvpn = t; break; }
                    }
                  } catch (e) {}
                }

                // 5. Stream logicals in 200 KB chunks over JavascriptInterface to avoid Binder limit
                bridge.onBeginLogicals();
                const chunkSize = 200000;
                for (let i = 0; i < logicalsText.length; i += chunkSize) {
                  bridge.onLogicalsChunk(logicalsText.slice(i, i + chunkSize));
                }
                bridge.onSyncComplete(vpnInfoJson, sampleOvpn, certJson, usedVer);
              } catch (err) {
                bridge.onSyncError(String(err));
              }
            })();
        """.trimIndent()

        webView.evaluateJavascript(js, null)
    }

    fun fallbackOkHttpSync(session: ProtonSession) {
        scope.launch {
            syncing = true
            statusBanner = copy.protonWebSyncing
            val res = ProtonApiClient.syncAccountConfigs(session, protonSettings)
            syncing = false
            syncDoneResult = res
            if (res.ok) {
                statusBanner = if (language == AppLanguage.FA) {
                    "${res.serverCount} کانفیگ (${res.wgCount} WireGuard • ${res.ovpnUdpCount} OpenVPN UDP • ${res.ovpnTcpCount} OpenVPN TCP) از ${res.countryCount} کشور اضافه شد!"
                } else {
                    "Added ${res.serverCount} configs (${res.wgCount} WG • ${res.ovpnUdpCount} UDP • ${res.ovpnTcpCount} TCP) from ${res.countryCount} countries!"
                }
                onSyncCompleted(ProtonStore.getSession(), res)
            } else {
                syncStarted.set(false)
                statusBanner = res.error ?: "Sync failed"
            }
        }
    }

    // Slow-load / blank-page timeout guard (never leaves user staring at empty canvas)
    LaunchedEffect(activeTab, currentUrl) {
        if (!loadedAnyPage && pageError == null) {
            delay(14_000L)
            if (!loadedAnyPage && pageError == null) {
                pageError = copy.protonWebErrorHint
            }
        }
    }

    // Detect auth cookie automatically right after login/signup completes
    LaunchedEffect(Unit) {
        while (capturedSession == null) {
            delay(1_400L)
            val found = readCookieSession()
            if (found != null) {
                capturedSession = found
                activeTab = 2
                mainHandler.post {
                    val wv = webViewRef ?: return@post
                    val urlNow = wv.url.orEmpty()
                    if (!urlNow.contains("/downloads")) {
                        wv.loadUrl(PROTON_DOWNLOADS_URL)
                    } else {
                        triggerInPageExtraction(wv, found)
                    }
                }
                break
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webViewRef?.stopLoading()
                webViewRef?.removeJavascriptInterface("AimobixProtonBridge")
                webViewRef?.destroy()
            }
            webViewRef = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BackHandler(enabled = true) {
            val wv = webViewRef
            if (wv != null && wv.canGoBack() && syncDoneResult == null) {
                wv.goBack()
            } else {
                onDismiss()
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF070911))
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Always-visible solid dark header with unmistakable Close button
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF101322))
                    .border(0.6.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Prominent Close button (always reachable, never hidden!)
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(Color(0xFFEF4444).copy(alpha = 0.22f))
                            .border(0.8.dp, Color(0xFFEF4444).copy(alpha = 0.55f), RoundedCornerShape(percent = 50))
                            .clickable(onClick = onDismiss)
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_ui_close),
                            contentDescription = copy.close,
                            tint = Color(0xFFFCA5A5),
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = copy.close,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFFECACA),
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Reload button
                        Text(
                            text = "↻",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = AimobixColors.AmberGold,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.10f))
                                .clickable {
                                    pageError = null
                                    loadedAnyPage = false
                                    webViewRef?.reload()
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        )

                        // Open in system browser fallback
                        Text(
                            text = copy.protonWebBrowser,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextPrimary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(percent = 50))
                                .background(Color.White.copy(alpha = 0.10f))
                                .clickable {
                                    val url = currentUrl.ifBlank { PROTON_LOGIN_URL }
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                    }
                                }
                                .padding(horizontal = 9.dp, vertical = 6.dp),
                        )

                        // Manual Sync Now trigger
                        Text(
                            text = copy.protonWebManualFetch,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black,
                            modifier = Modifier
                                .clip(RoundedCornerShape(percent = 50))
                                .background(AimobixColors.ConnectedGreen)
                                .clickable {
                                    val s = capturedSession ?: readCookieSession()
                                    if (s != null) {
                                        capturedSession = s
                                        syncStarted.set(false)
                                        val wv = webViewRef
                                        if (wv != null && wv.url.orEmpty().contains("account.protonvpn.com")) {
                                            triggerInPageExtraction(wv, s)
                                        } else {
                                            fallbackOkHttpSync(s)
                                        }
                                    } else {
                                        statusBanner = if (language == AppLanguage.FA) {
                                            "ابتدا ورود یا ثبت‌نام را کامل کنید"
                                        } else {
                                            "Complete sign in / sign up first"
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }

                // Navigation tabs: Sign in | Sign up | Downloads
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AuthModePill(
                        label = copy.protonWebSignIn,
                        selected = activeTab == 0,
                        onClick = {
                            activeTab = 0
                            pageError = null
                            loadedAnyPage = false
                            webViewRef?.loadUrl(PROTON_LOGIN_URL)
                        },
                    )
                    AuthModePill(
                        label = copy.protonWebSignUp,
                        selected = activeTab == 1,
                        onClick = {
                            activeTab = 1
                            pageError = null
                            loadedAnyPage = false
                            webViewRef?.loadUrl(PROTON_SIGNUP_URL)
                        },
                    )
                    AuthModePill(
                        label = copy.protonWebDownloads,
                        selected = activeTab == 2,
                        onClick = {
                            activeTab = 2
                            pageError = null
                            loadedAnyPage = false
                            webViewRef?.loadUrl(PROTON_DOWNLOADS_URL)
                        },
                    )
                    Spacer(modifier = Modifier.weight(1f))
                }

                Text(
                    text = currentUrl,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = AimobixColors.TextSecondary.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (progress in 1..99) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress / 100f)
                        .height(2.5.dp)
                        .background(AimobixColors.AmberGold),
                )
            }

            // Main WebView canvas (dark background — NEVER blinding white!)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color(0xFF0D1020)),
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            webViewRef = this
                            setBackgroundColor(android.graphics.Color.parseColor("#0D1020"))
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.javaScriptCanOpenWindowsAutomatically = true
                            settings.setSupportMultipleWindows(false)
                            settings.cacheMode = WebSettings.LOAD_DEFAULT
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.textZoom = 100
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            // Remove `; wv` marker so Proton/hCaptcha serve normal mobile web pages.
                            val ua = settings.userAgentString.orEmpty()
                            if (ua.contains("; wv")) {
                                settings.userAgentString = ua.replace("; wv", "")
                            }
                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)
                            cm.setAcceptThirdPartyCookies(this, true)

                            val jsBridge = object {
                                @JavascriptInterface
                                fun onBeginLogicals() {
                                    synchronized(logicalsChunks) { logicalsChunks.setLength(0) }
                                }

                                @JavascriptInterface
                                fun onLogicalsChunk(chunk: String) {
                                    synchronized(logicalsChunks) { logicalsChunks.append(chunk) }
                                }

                                @JavascriptInterface
                                fun onSyncComplete(
                                    vpnInfoJson: String,
                                    sampleOvpn: String,
                                    certJson: String,
                                    usedVersion: String,
                                ) {
                                    val fullLogicals = synchronized(logicalsChunks) { logicalsChunks.toString() }
                                    val active = capturedSession ?: readCookieSession() ?: return
                                    scope.launch {
                                        val res = ProtonApiClient.ingestWebViewSyncPayload(
                                            session = active,
                                            protonSettings = protonSettings,
                                            logicalsJson = fullLogicals,
                                            vpnInfoJson = vpnInfoJson,
                                            sampleOvpnText = sampleOvpn,
                                            certJson = certJson,
                                            appVersionUsed = usedVersion,
                                        )
                                        syncing = false
                                        syncDoneResult = res
                                        if (res.ok) {
                                            statusBanner = if (language == AppLanguage.FA) {
                                                "${res.serverCount} کانفیگ (${res.wgCount} WireGuard • ${res.ovpnUdpCount} OpenVPN UDP • ${res.ovpnTcpCount} OpenVPN TCP) از ${res.countryCount} کشور اضافه شد!"
                                            } else {
                                                "Added ${res.serverCount} configs (${res.wgCount} WG • ${res.ovpnUdpCount} UDP • ${res.ovpnTcpCount} TCP) from ${res.countryCount} countries!"
                                            }
                                            onSyncCompleted(ProtonStore.getSession(), res)
                                        } else {
                                            fallbackOkHttpSync(active)
                                        }
                                    }
                                }

                                @JavascriptInterface
                                fun onSyncError(reason: String) {
                                    AppLog.warn(LogCategory.PROTON, "WebView JS sync fallback ($reason)")
                                    val active = capturedSession ?: readCookieSession()
                                    if (active != null) fallbackOkHttpSync(active)
                                }
                            }
                            addJavascriptInterface(jsBridge, "AimobixProtonBridge")

                            // Auto-import ANY .conf or .ovpn downloaded manually from /downloads!
                            setDownloadListener { url, userAgent, contentDisposition, _, _ ->
                                if (url.isNullOrBlank()) return@setDownloadListener
                                scope.launch {
                                    val imported = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val cookies = CookieManager.getInstance().getCookie(url).orEmpty()
                                            val req = Request.Builder()
                                                .url(url)
                                                .apply {
                                                    if (cookies.isNotBlank()) header("Cookie", cookies)
                                                    if (!userAgent.isNullOrBlank()) header("User-Agent", userAgent)
                                                }
                                                .get()
                                                .build()
                                            downloadClient.newCall(req).execute().use { resp ->
                                                if (!resp.isSuccessful) return@runCatching null
                                                val text = resp.body?.string().orEmpty()
                                                val guessName = contentDisposition
                                                    ?.let { Regex("filename=\"?([^\";]+)\"?").find(it)?.groupValues?.getOrNull(1) }
                                                    ?: url.substringAfterLast('/').substringBefore('?')
                                                val parsed = ProtonConfigBuilder.parseCustomConfig(guessName, text)
                                                if (parsed != null) {
                                                    ProtonStore.addCustomServer(parsed)
                                                    parsed
                                                } else null
                                            }
                                        }.getOrNull()
                                    }
                                    if (imported != null) {
                                        statusBanner = if (language == AppLanguage.FA) {
                                            "کانفیگ ${imported.name} (${imported.protocol.badge}) اضافه شد!"
                                        } else {
                                            "Imported ${imported.name} (${imported.protocol.badge})!"
                                        }
                                        onConfigImported()
                                    }
                                }
                            }

                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                    if (newProgress >= 35) loadedAnyPage = true
                                }
                            }

                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val uri = request?.url ?: return false
                                    val scheme = uri.scheme.orEmpty().lowercase()
                                    // Allow ALL HTTPS navigations inside WebView so Proton/captcha/redirect flows never break!
                                    if (scheme == "https") return false
                                    return true
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    if (!url.isNullOrBlank()) currentUrl = url
                                    pageError = null
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    loadedAnyPage = true
                                    if (!url.isNullOrBlank()) currentUrl = url
                                    CookieManager.getInstance().flush()
                                    val found = capturedSession ?: readCookieSession()
                                    if (found != null) {
                                        capturedSession = found
                                        val nowUrl = url.orEmpty()
                                        if (nowUrl.contains("account.protonvpn.com/downloads") && view != null) {
                                            triggerInPageExtraction(view, found)
                                        } else if (nowUrl.contains("account.protonvpn.com") && !nowUrl.contains("/login") && !nowUrl.contains("/signup") && view != null) {
                                            activeTab = 2
                                            view.loadUrl(PROTON_DOWNLOADS_URL)
                                        }
                                    }
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?,
                                ) {
                                    super.onReceivedError(view, request, error)
                                    if (request?.isForMainFrame == true) {
                                        val desc = error?.description?.toString().orEmpty()
                                        pageError = "${copy.protonWebErrorHint}\n($desc)".trim()
                                        AppLog.warn(LogCategory.PROTON, "WebView main-frame error: $desc")
                                    }
                                }

                                override fun onReceivedHttpError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    errorResponse: WebResourceResponse?,
                                ) {
                                    super.onReceivedHttpError(view, request, errorResponse)
                                    if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                                        pageError = "${copy.protonWebErrorHint}\n(HTTP ${errorResponse?.statusCode})"
                                    }
                                }

                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: SslErrorHandler?,
                                    error: SslError?,
                                ) {
                                    // Never bypass TLS verification — show honest error instead.
                                    handler?.cancel()
                                    pageError = "${copy.protonWebErrorHint}\n(TLS error ${error?.primaryError})"
                                }

                                override fun onRenderProcessGone(
                                    view: WebView?,
                                    detail: RenderProcessGoneDetail?,
                                ): Boolean {
                                    pageError = copy.protonWebErrorHint
                                    return true
                                }
                            }

                            loadUrl(PROTON_LOGIN_URL)
                        }
                    },
                )

                // Dark loading indicator on initial connect so screen is never pure white/blank
                if (!loadedAnyPage && pageError == null && progress < 35) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(color = AimobixColors.AmberGold, strokeWidth = 2.5.dp)
                        Text(
                            text = if (language == AppLanguage.FA) "در حال بارگذاری account.protonvpn.com…" else "Loading account.protonvpn.com…",
                            fontSize = 12.sp,
                            color = AimobixColors.TextSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                // Helpful error card (Retry / Open in Browser / Close)
                if (pageError != null) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(20.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(Color(0xFF14182A).copy(alpha = 0.96f))
                            .border(1.dp, AimobixColors.ErrorRed.copy(alpha = 0.50f), RoundedCornerShape(20.dp))
                            .padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = pageError.orEmpty(),
                            fontSize = 12.5.sp,
                            color = AimobixColors.TextPrimary,
                            textAlign = TextAlign.Center,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = copy.protonWebReload,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.Black,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(AimobixColors.AmberGold)
                                    .clickable {
                                        pageError = null
                                        loadedAnyPage = false
                                        webViewRef?.loadUrl(
                                            when (activeTab) {
                                                1 -> PROTON_SIGNUP_URL
                                                2 -> PROTON_DOWNLOADS_URL
                                                else -> PROTON_LOGIN_URL
                                            }
                                        )
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                            Text(
                                text = copy.protonWebBrowser,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AimobixColors.TextPrimary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(Color.White.copy(alpha = 0.14f))
                                    .clickable {
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PROTON_DOWNLOADS_URL)))
                                        }
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }

            // Bottom live sync & completion banner
            if (syncing || statusBanner.isNotBlank() || syncDoneResult != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (syncDoneResult?.ok == true) Color(0xFF0A261B) else Color(0xFF141828))
                        .border(0.7.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (syncing) {
                            CircularProgressIndicator(
                                color = AimobixColors.ConnectedGreen,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Text(
                            text = statusBanner.ifBlank { copy.protonWebSyncing },
                            fontSize = 11.5.sp,
                            color = if (syncDoneResult?.ok == true) AimobixColors.ConnectedGreen else AimobixColors.TextPrimary,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    if (syncDoneResult?.ok == true) {
                        Text(
                            text = copy.protonWebViewConfigs,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(percent = 50))
                                .background(AimobixColors.ConnectedGreen)
                                .clickable(onClick = onDismiss)
                                .padding(vertical = 9.dp),
                        )
                    }
                }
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
