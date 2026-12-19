package io.aimobix.vpn.ui.components

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import io.aimobix.vpn.engine.proton.ProtonApiClient
import io.aimobix.vpn.engine.proton.ProtonConfigBuilder
import io.aimobix.vpn.engine.proton.ProtonSession
import io.aimobix.vpn.engine.proton.ProtonStore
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

private const val PROTON_HOST_COM = "https://account.protonvpn.com"
private const val PROTON_HOST_ME = "https://account.proton.me"
private val PROTON_COOKIE_SCOPES = listOf(
    "$PROTON_HOST_COM/api/vpn/v2",
    "$PROTON_HOST_COM/api/core/v4",
    "$PROTON_HOST_COM/api",
    PROTON_HOST_COM,
    "$PROTON_HOST_ME/api/vpn/v2",
    "$PROTON_HOST_ME/api/core/v4",
    "$PROTON_HOST_ME/api",
    PROTON_HOST_ME,
)
private val AUTH_COOKIE_REGEX = Regex("AUTH-([A-Za-z0-9_\\-]+=*)=([^;\\s]+)")
private val SESSION_ID_REGEX = Regex("Session-Id=([^;\\s]+)")

/**
 * Pure 100% full-screen in-hierarchy Proton VPN WebView overlay:
 *  - ZERO top bar buttons (completely clean edge-to-edge web view compatible with ALL Android phones,
 *    notches, punch-holes, gesture bars & soft keyboards via `statusBarsPadding`, `navigationBarsPadding`,
 *    and `imePadding`). Android Back navigates history or exits cleanly.
 *  - Fixes the critical `Path=/api` cookie bug: reads `CookieManager` across ALL Proton `/api` path scopes
 *    AND runs a quiet same-origin `credentials: 'include'` session detector every 2s that works even
 *    with `HttpOnly` cookies (discovers `x-pm-uid` via multi-path cookies, `/api/auth/v4/sessions`,
 *    `localStorage`, `sessionStorage`, or `/u/<localId>/`).
 *  - The moment login OR signup completes (even right on the `Proton Free` dashboard!), silently fetches
 *    ALL WireGuard, OpenVPN UDP & OpenVPN TCP configs + certs + creds, flashes a crisp bottom confirmation,
 *    and auto-closes straight into the Proton Configs sheet!
 */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
fun ProtonAuthWebViewDialog(
    visible: Boolean,
    initialUrl: String = "$PROTON_HOST_COM/login",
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

    var useMeMirror by remember { mutableStateOf(initialUrl.contains("account.proton.me")) }
    val baseHost = if (useMeMirror) PROTON_HOST_ME else PROTON_HOST_COM
    val loginUrl = "$baseHost/login"

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember { mutableStateOf(initialUrl.ifBlank { loginUrl }) }
    var progress by remember { mutableIntStateOf(0) }
    var domRendered by remember { mutableStateOf(false) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var reloadNonce by remember { mutableIntStateOf(0) }
    var capturedSession by remember { mutableStateOf<ProtonSession?>(null) }
    var syncing by remember { mutableStateOf(false) }
    var syncDoneResult by remember { mutableStateOf<ProtonApiClient.SyncResult?>(null) }
    var statusBanner by remember { mutableStateOf("") }

    fun readCookieSession(): ProtonSession? {
        val cm = CookieManager.getInstance()
        val combined = PROTON_COOKIE_SCOPES.mapNotNull { scopeUrl ->
            runCatching { cm.getCookie(scopeUrl) }.getOrNull()
        }.joinToString("; ")
        val authMatch = AUTH_COOKIE_REGEX.find(combined) ?: return null
        val uid = authMatch.groupValues[1].trim()
        val token = authMatch.groupValues[2].trim()
        if (uid.isBlank() || token.isBlank()) return null
        val sessionId = SESSION_ID_REGEX.find(combined)?.groupValues?.getOrNull(1).orEmpty().trim()
        val base = ProtonStore.getSession()
        return if (base.uid == uid && base.hasEd25519Identity) {
            base.copy(authToken = token, sessionId = sessionId, fetchedAtEpochMs = System.currentTimeMillis())
        } else {
            val preserveIdentity = base.hasEd25519Identity && (base.uid.isBlank() || base.uid == uid || base.uid == "web-session")
            val seed = if (preserveIdentity) {
                base.copy(
                    uid = uid,
                    authToken = token,
                    sessionId = sessionId,
                    fetchedAtEpochMs = System.currentTimeMillis(),
                )
            } else {
                ProtonSession(
                    uid = uid,
                    authToken = token,
                    sessionId = sessionId,
                    fetchedAtEpochMs = System.currentTimeMillis(),
                )
            }
            ProtonApiClient.ensureKeyPair(seed, persist = true)
        }
    }

    fun readKnownUidHint(): String = readCookieSession()?.uid.orEmpty()

    fun probeDomHydration(wv: WebView?) {
        wv ?: return
        wv.evaluateJavascript("(function(){try{return (document.body && document.body.innerText && document.body.innerText.trim().length > 0) ? 1 : 0;}catch(e){return 0;}})()") { res ->
            if (res == "1" || res == "\"1\"") {
                domRendered = true
                pageError = null
            }
        }
    }

    /**
     * Same-origin background probe + full extractor.
     * Safe to invoke every 2s: does NOT navigate away or disturb login/signup inputs!
     * Detects active auth even when `AUTH-<uid>` is `HttpOnly` + `Path=/api`.
     */
    fun runAutoSessionProbeAndExtract(webView: WebView, cookieSession: ProtonSession?) {
        if (syncStarted.get()) return
        // CRITICAL: persist = true & reuse existing Ed25519 identity so the cert registered by JS
        // matches the EXACT WireGuard private key later sent by ProtonTunnelService!
        val existingStored = ProtonStore.getSession()
        val chosenSeed = when {
            cookieSession != null && cookieSession.hasEd25519Identity -> cookieSession
            cookieSession != null && existingStored.hasEd25519Identity -> existingStored.copy(
                uid = cookieSession.uid,
                authToken = cookieSession.authToken,
                sessionId = cookieSession.sessionId,
            )
            cookieSession != null -> cookieSession
            else -> existingStored
        }
        val sessionSeed = ProtonApiClient.ensureKeyPair(chosenSeed, persist = true)
        capturedSession = sessionSeed

        val uidEsc = JSONObject.quote(sessionSeed.uid)
        val tokenEsc = JSONObject.quote(sessionSeed.authToken)
        val edPemEsc = JSONObject.quote(sessionSeed.ed25519PublicPem)
        val fullVer = JSONObject.quote(ProtonSession.FULL_LIST_APP_VERSION)
        val fallbackVer = JSONObject.quote(ProtonSession.DEFAULT_WEB_APP_VERSION)

        val js = """
            (async () => {
              if (window.__aimobixExtractInFlight) return;
              const bridge = window.AimobixProtonBridge;
              if (!bridge) return;
              const host = location.hostname || '';
              if (!host.includes('proton')) return;

              window.__aimobixExtractInFlight = true;
              try {
                const verMeta = (document.body ? document.body.innerText : '').match(/Version\s+(5\.\d+\.\d+\.\d+)/);
                const webVer = verMeta ? ('web-vpn-settings@' + verMeta[1]) : $fallbackVer;

                const uidCandidates = [];
                const addUid = (v) => {
                  const s = (v || '').trim();
                  if (s && s.length >= 6 && !uidCandidates.includes(s)) uidCandidates.push(s);
                };
                addUid($uidEsc);

                // Scan document.cookie & web storage for UID hints (handles SSO & SPA stores)
                try {
                  const cm = (document.cookie || '').matchAll(/AUTH-([A-Za-z0-9_\-]+=*)=/g);
                  for (const m of cm) addUid(m[1]);
                } catch (e) {}
                try {
                  for (const store of [window.localStorage, window.sessionStorage]) {
                    if (!store) continue;
                    for (let i = 0; i < store.length; i++) {
                      const k = store.key(i) || '';
                      if (k.startsWith('ps-') || k.toLowerCase().includes('uid') || k.toLowerCase().includes('session')) {
                        const raw = store.getItem(k) || '';
                        const um = raw.match(/"UID"\s*:\s*"([^"]+)"/) || raw.match(/"uid"\s*:\s*"([^"]+)"/);
                        if (um) addUid(um[1]);
                      }
                    }
                  }
                } catch (e) {}

                const makeHeaders = (ver, uid) => {
                  const h = {
                    'Accept': 'application/vnd.protonmail.v1+json',
                    'x-pm-appversion': ver
                  };
                  if (uid) h['x-pm-uid'] = uid;
                  return h;
                };

                // If no UID hint yet, ask Proton's session endpoint directly using HttpOnly cookies
                if (uidCandidates.length === 0) {
                  for (const sep of ['/api/auth/v4/sessions', '/api/core/v4/users']) {
                    try {
                      const sr = await fetch(sep, { credentials: 'include', headers: makeHeaders(webVer, '') });
                      if (sr.ok) {
                        const txt = await sr.text();
                        const um = txt.match(/"UID"\s*:\s*"([^"]+)"/);
                        if (um) addUid(um[1]);
                        if (Array.from(txt.matchAll(/"UID"\s*:\s*"([^"]+)"/g)).length > 0) {
                          for (const m of txt.matchAll(/"UID"\s*:\s*"([^"]+)"/g)) addUid(m[1]);
                        }
                      }
                    } catch (e) {}
                  }
                }

                // Always attempt '' once as well in case browser cookies alone authorize /api/vpn/v2
                const probeUids = uidCandidates.length > 0 ? uidCandidates : [''];
                let activeUid = '';
                let vpnInfoJson = '';
                let userEmail = '';
                for (const u of probeUids) {
                  for (const ep of ['/api/vpn/v2', '/api/vpn/v1']) {
                    try {
                      const vr = await fetch(ep, { credentials: 'include', headers: makeHeaders(webVer, u) });
                      if (vr.ok) {
                        const t = await vr.text();
                        if (t.includes('"VPN"')) {
                          vpnInfoJson = t;
                          activeUid = u;
                          break;
                        }
                      }
                    } catch (e) {}
                  }
                  if (vpnInfoJson) break;
                }

                if (!vpnInfoJson) return; // User has not finished sign in / sign up yet

                // Authenticated! Notify Kotlin so it guards against duplicate runs & shows bottom pill
                if (!bridge.onTryBeginSync(activeUid, $tokenEsc)) return;

                try {
                  const ur = await fetch('/api/core/v4/users', { credentials: 'include', headers: makeHeaders(webVer, activeUid) });
                  if (ur.ok) {
                    const uObj = await ur.json();
                    const em = (uObj && uObj.User && uObj.User.Email) ? String(uObj.User.Email) : '';
                    if (em) userEmail = em;
                  }
                } catch (e) {}

                let certJson = '';
                let certStatus = 0;
                for (const cver of [webVer, $fullVer]) {
                  try {
                    const cr = await fetch('/api/vpn/v1/certificate', {
                      method: 'POST',
                      credentials: 'include',
                      headers: Object.assign({'Content-Type': 'application/json'}, makeHeaders(cver, activeUid)),
                      body: JSON.stringify({
                        ClientPublicKey: $edPemEsc,
                        ClientPublicKeyMode: 'EC',
                        DeviceName: 'Aimobix-Android',
                        Mode: 'session',
                        Features: []
                      })
                    });
                    certStatus = cr.status;
                    if (cr.ok) {
                      certJson = await cr.text();
                      break;
                    }
                  } catch (e) {}
                }

                let logicalsText = '';
                let usedVer = webVer;
                const attempts = [
                  ['/api/vpn/v1/logicals?WithIpV6=1&SecureCoreFilter=0', $fullVer],
                  ['/api/vpn/v1/logicals?WithIpV6=1&SecureCoreFilter=0', webVer],
                  ['/api/vpn/v1/logicals?WithIpV6=1', webVer]
                ];
                for (const [u, v] of attempts) {
                  try {
                    const lr = await fetch(u, { credentials: 'include', headers: makeHeaders(v, activeUid) });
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
                if (sampleId) ovpnAttempts.push('/api/vpn/v1/config?Platform=Android&LogicalID=' + encodeURIComponent(sampleId) + '&Protocol=udp');
                ovpnAttempts.push('/api/vpn/v1/config?Country=' + encodeURIComponent(sampleCC) + '&Platform=Linux&Protocol=udp');
                ovpnAttempts.push('/api/vpn/v1/config?Country=NL&Platform=Linux&Protocol=udp');
                for (const ou of ovpnAttempts) {
                  try {
                    const or = await fetch(ou, { credentials: 'include', headers: makeHeaders(webVer, activeUid) });
                    if (or.ok) {
                      const t = await or.text();
                      if (t.includes('<ca>') || t.includes('BEGIN CERTIFICATE')) { sampleOvpn = t; break; }
                    }
                  } catch (e) {}
                }

                bridge.onBeginLogicals();
                const chunkSize = 200000;
                for (let i = 0; i < logicalsText.length; i += chunkSize) {
                  bridge.onLogicalsChunk(logicalsText.slice(i, i + chunkSize));
                }
                bridge.onSyncComplete(activeUid, vpnInfoJson, sampleOvpn, certJson, certStatus, usedVer, userEmail);
              } catch (err) {
                if (bridge.isSyncActive()) bridge.onSyncError(String(err));
              } finally {
                window.__aimobixExtractInFlight = false;
              }
            })();
        """.trimIndent()

        webView.evaluateJavascript(js, null)
    }

    fun fallbackOkHttpSync(session: ProtonSession) {
        if (!session.isLoggedIn) {
            syncStarted.set(false)
            syncing = false
            return
        }
        scope.launch {
            syncing = true
            statusBanner = copy.protonWebSyncing
            val res = ProtonApiClient.syncAccountConfigs(session, protonSettings)
            syncing = false
            if (res.ok) {
                syncDoneResult = res
                statusBanner = if (language == AppLanguage.FA) {
                    "کانفیگ‌ها اضافه شد ✓"
                } else {
                    "Configs added ✓"
                }
                onSyncCompleted(ProtonStore.getSession(), res)
                delay(1_100L)
                onDismiss()
            } else {
                syncStarted.set(false)
                statusBanner = res.error ?: ""
            }
        }
    }

    // Real DOM hydration watchdog (surfaces recovery card ONLY when page truly stays blank)
    LaunchedEffect(reloadNonce, currentUrl) {
        repeat(6) {
            delay(2_000L)
            if (domRendered || pageError != null) return@LaunchedEffect
            mainHandler.post { probeDomHydration(webViewRef) }
        }
        if (!domRendered && pageError == null) {
            pageError = copy.protonWebErrorHint
            AppLog.warn(LogCategory.PROTON, "WebView DOM remained empty after 12s on $currentUrl")
        }
    }

    // Quiet automatic session detection loop (works for Sign In, Sign Up, AND already-logged-in dashboard!)
    LaunchedEffect(Unit) {
        delay(1_600L)
        while (syncDoneResult == null) {
            if (!syncStarted.get()) {
                val cookieSess = readCookieSession()
                mainHandler.post {
                    val wv = webViewRef ?: return@post
                    val urlNow = wv.url.orEmpty()
                    if (urlNow.contains("protonvpn.com") || urlNow.contains("proton.me")) {
                        runAutoSessionProbeAndExtract(wv, cookieSess)
                    }
                }
            }
            delay(2_200L)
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

    BackHandler(enabled = true) {
        val wv = webViewRef
        if (wv != null && wv.canGoBack() && syncDoneResult == null) {
            wv.goBack()
        } else {
            onDismiss()
        }
    }

    // Pure 100% edge-to-edge full-screen WebView — ZERO top buttons!
    Column(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(90f)
            .background(Color(0xFF0D1020))
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        if (progress in 1..99) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progress / 100f)
                    .height(2.5.dp)
                    .background(AimobixColors.AmberGold),
            )
        }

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
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        setLayerType(View.LAYER_TYPE_HARDWARE, null)
                        setBackgroundColor(android.graphics.Color.parseColor("#0D1020"))
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.setSupportZoom(true)
                        settings.builtInZoomControls = false
                        settings.displayZoomControls = false
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        @Suppress("DEPRECATION")
                        settings.allowFileAccessFromFileURLs = false
                        @Suppress("DEPRECATION")
                        settings.allowUniversalAccessFromFileURLs = false
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            settings.safeBrowsingEnabled = true
                        }
                        settings.javaScriptCanOpenWindowsAutomatically = true
                        settings.setSupportMultipleWindows(false)
                        settings.cacheMode = WebSettings.LOAD_DEFAULT
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        val ua = settings.userAgentString.orEmpty()
                        if (ua.contains("; wv")) {
                            settings.userAgentString = ua.replace("; wv", "")
                        }
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(this, true)
                        settings.saveFormData = false
                        @Suppress("DEPRECATION")
                        settings.savePassword = false

                        val isTrustedOrigin: () -> Boolean = {
                            val host = runCatching { Uri.parse(currentUrl).host?.lowercase().orEmpty() }.getOrDefault("")
                            host == "protonvpn.com" || host.endsWith(".protonvpn.com") ||
                                host == "proton.me" || host.endsWith(".proton.me")
                        }

                        val jsBridge = object {
                            @JavascriptInterface
                            fun onTryBeginSync(detectedUid: String, tokenHint: String): Boolean {
                                if (!isTrustedOrigin()) return false
                                if (!syncStarted.compareAndSet(false, true)) return false
                                val cookieSess = readCookieSession()
                                val current = capturedSession?.takeIf { it.hasEd25519Identity }
                                    ?: ProtonStore.getSession().takeIf { it.hasEd25519Identity }
                                    ?: cookieSess
                                    ?: ProtonStore.getSession()
                                val uid = detectedUid.ifBlank { cookieSess?.uid.orEmpty() }.ifBlank { current.uid }.ifBlank { "web-session" }
                                val tok = tokenHint.ifBlank { cookieSess?.authToken.orEmpty() }.ifBlank { current.authToken }.ifBlank { "cookie-session" }
                                val base = ProtonApiClient.ensureKeyPair(
                                    current.copy(
                                        uid = uid,
                                        authToken = tok,
                                        sessionId = cookieSess?.sessionId?.ifBlank { current.sessionId } ?: current.sessionId,
                                        fetchedAtEpochMs = System.currentTimeMillis(),
                                    ),
                                    persist = true,
                                )
                                ProtonStore.saveSession(base)
                                mainHandler.post {
                                    capturedSession = base
                                    syncing = true
                                    statusBanner = copy.protonWebSyncing
                                }
                                AppLog.info(LogCategory.PROTON, "Proton session detected via in-page API; extracting all protocols…")
                                return true
                            }

                            @JavascriptInterface
                            fun isSyncActive(): Boolean = syncStarted.get()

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
                                detectedUid: String,
                                vpnInfoJson: String,
                                sampleOvpn: String,
                                certJson: String,
                                certHttpStatus: Int,
                                usedVersion: String,
                                userEmail: String,
                            ) {
                                if (!isTrustedOrigin()) {
                                    syncStarted.set(false)
                                    return
                                }
                                val fullLogicals = synchronized(logicalsChunks) { logicalsChunks.toString() }
                                val cookieSess = readCookieSession()
                                val identitySource = capturedSession?.takeIf { it.hasEd25519Identity }
                                    ?: ProtonStore.getSession().takeIf { it.hasEd25519Identity }
                                    ?: cookieSess
                                    ?: ProtonStore.getSession()
                                val active = ProtonApiClient.ensureKeyPair(
                                    identitySource.copy(
                                        uid = detectedUid.ifBlank { identitySource.uid }.ifBlank { "web-session" },
                                        authToken = cookieSess?.authToken?.ifBlank { identitySource.authToken }
                                            ?: identitySource.authToken.ifBlank { "cookie-session" },
                                        sessionId = cookieSess?.sessionId?.ifBlank { identitySource.sessionId }
                                            ?: identitySource.sessionId,
                                        accountEmail = userEmail.ifBlank { identitySource.accountEmail },
                                    ),
                                    persist = true,
                                )
                                scope.launch {
                                    val res = ProtonApiClient.ingestWebViewSyncPayload(
                                        session = active,
                                        protonSettings = protonSettings,
                                        logicalsJson = fullLogicals,
                                        vpnInfoJson = vpnInfoJson,
                                        sampleOvpnText = sampleOvpn,
                                        certJson = certJson,
                                        certHttpStatus = certHttpStatus,
                                        appVersionUsed = usedVersion,
                                        userEmail = userEmail,
                                    )
                                    syncing = false
                                    if (res.ok) {
                                        syncDoneResult = res
                                        statusBanner = if (language == AppLanguage.FA) {
                                            "کانفیگ‌ها اضافه شد ✓"
                                        } else {
                                            "Configs added ✓"
                                        }
                                        onSyncCompleted(ProtonStore.getSession(), res)
                                        delay(1_100L)
                                        onDismiss()
                                    } else if (active.isLoggedIn && !active.authToken.equals("cookie-session")) {
                                        fallbackOkHttpSync(active)
                                    } else {
                                        syncStarted.set(false)
                                        statusBanner = res.error ?: ""
                                    }
                                }
                            }

                            @JavascriptInterface
                            fun onSyncError(reason: String) {
                                AppLog.warn(LogCategory.PROTON, "WebView JS sync error ($reason)")
                                val active = capturedSession ?: readCookieSession()
                                if (active != null && active.isLoggedIn && active.authToken != "cookie-session") {
                                    fallbackOkHttpSync(active)
                                } else {
                                    syncStarted.set(false)
                                    mainHandler.post { syncing = false }
                                }
                            }
                        }
                        addJavascriptInterface(jsBridge, "AimobixProtonBridge")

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
                                        "کانفیگ اضافه شد ✓"
                                    } else {
                                        "Config imported ✓"
                                    }
                                    onConfigImported()
                                }
                            }
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                progress = newProgress
                                if (newProgress >= 85) {
                                    probeDomHydration(view)
                                }
                            }

                            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                                if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                    AppLog.warn(
                                        LogCategory.PROTON,
                                        "WebView JS error: ${consoleMessage.message().orEmpty().take(180)}"
                                    )
                                }
                                return true
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                val scheme = request?.url?.scheme.orEmpty().lowercase()
                                return scheme != "https"
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                if (!url.isNullOrBlank()) currentUrl = url
                                domRendered = false
                                pageError = null
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (!url.isNullOrBlank()) currentUrl = url
                                probeDomHydration(view)
                                CookieManager.getInstance().flush()
                                if (view != null && !syncStarted.get() &&
                                    (url.orEmpty().contains("protonvpn.com") || url.orEmpty().contains("proton.me"))
                                ) {
                                    runAutoSessionProbeAndExtract(view, readCookieSession())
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
                                val code = errorResponse?.statusCode ?: 0
                                if (request?.isForMainFrame == true && code >= 400 && !domRendered) {
                                    pageError = "${copy.protonWebErrorHint}\n(HTTP $code)"
                                    AppLog.warn(LogCategory.PROTON, "WebView HTTP $code on ${request.url}")
                                }
                            }

                            override fun onReceivedSslError(
                                view: WebView?,
                                handler: SslErrorHandler?,
                                error: SslError?,
                            ) {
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

                        val startUrl = initialUrl.ifBlank { loginUrl }
                        val mustWipeWeb = !ProtonStore.getSession().isLoggedIn || ProtonStore.needsWebCookieWipe()
                        if (mustWipeWeb) {
                            clearCache(true)
                            clearHistory()
                            clearFormData()
                            runCatching { android.webkit.WebStorage.getInstance().deleteAllData() }
                            runCatching {
                                val db = android.webkit.WebViewDatabase.getInstance(context)
                                db.clearFormData()
                                db.clearHttpAuthUsernamePassword()
                            }
                            cm.removeSessionCookies {
                                cm.removeAllCookies {
                                    cm.flush()
                                    ProtonStore.clearWebCookieWipeFlag()
                                    loadUrl(startUrl)
                                }
                            }
                        } else {
                            loadUrl(startUrl)
                        }
                    }
                },
            )

            if (!domRendered && pageError == null) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(color = AimobixColors.AmberGold, strokeWidth = 2.5.dp)
                    Text(
                        text = if (language == AppLanguage.FA) "در حال بارگذاری…" else "Loading…",
                        fontSize = 11.5.sp,
                        color = AimobixColors.TextSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            if (pageError != null) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(20.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color(0xFF14182A).copy(alpha = 0.96f))
                        .border(1.dp, AimobixColors.ErrorRed.copy(alpha = 0.50f), RoundedCornerShape(22.dp))
                        .padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = pageError.orEmpty(),
                        fontSize = 12.sp,
                        color = AimobixColors.TextPrimary,
                        textAlign = TextAlign.Center,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = copy.protonWebReload,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black,
                            modifier = Modifier
                                .clip(RoundedCornerShape(percent = 50))
                                .background(AimobixColors.AmberGold)
                                .clickable {
                                    pageError = null
                                    domRendered = false
                                    reloadNonce++
                                    webViewRef?.loadUrl(currentUrl.ifBlank { loginUrl })
                                }
                                .padding(horizontal = 13.dp, vertical = 8.dp),
                        )
                        Text(
                            text = if (useMeMirror) "protonvpn.com" else copy.protonMirrorMe,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF93C5FD),
                            modifier = Modifier
                                .clip(RoundedCornerShape(percent = 50))
                                .background(Color(0xFF60A5FA).copy(alpha = 0.16f))
                                .clickable {
                                    useMeMirror = !useMeMirror
                                    val next = if (!useMeMirror) "$PROTON_HOST_COM/login" else "$PROTON_HOST_ME/login"
                                    pageError = null
                                    domRendered = false
                                    currentUrl = next
                                    reloadNonce++
                                    webViewRef?.loadUrl(next)
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                        Text(
                            text = copy.protonWebBrowser,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AimobixColors.TextPrimary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(percent = 50))
                                .background(Color.White.copy(alpha = 0.14f))
                                .clickable {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl.ifBlank { loginUrl })))
                                    }
                                }
                                .padding(horizontal = 13.dp, vertical = 8.dp),
                        )
                    }
                    Text(
                        text = copy.close,
                        fontSize = 11.sp,
                        color = AimobixColors.TextSecondary,
                        modifier = Modifier
                            .clickable(onClick = onDismiss)
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
            }
        }

        // Only appears when actively extracting configs or briefly confirming success!
        if (syncing || statusBanner.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (syncDoneResult?.ok == true) Color(0xFF0A261B) else Color(0xFF141828))
                    .border(0.7.dp, Color.White.copy(alpha = 0.14f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (syncing) {
                    CircularProgressIndicator(
                        color = AimobixColors.ConnectedGreen,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = statusBanner.ifBlank { copy.protonWebSyncing },
                    fontSize = 11.5.sp,
                    color = if (syncDoneResult?.ok == true) AimobixColors.ConnectedGreen else AimobixColors.TextPrimary,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
