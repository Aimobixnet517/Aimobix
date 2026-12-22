package io.aimobix.vpn.engine.proton

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Sends the certificate request from the signed-in web origin itself. The browser engine owns the
 * HttpOnly, path-scoped and rotating Proton cookies, so it can renew an expired access token the
 * same way the Proton web app does; a Cookie header rebuilt by the app is rejected with 401.
 */
internal object ProtonWebCertificate {
    private val origins = listOf("https://account.proton.me", "https://account.protonvpn.com")

    data class Response(val origin: String, val status: Int, val body: String)

    /** Origins that hold a browser sign-in for [uid]. */
    fun signedInOrigins(uid: String): List<String> {
        val cookies = runCatching { CookieManager.getInstance() }.getOrNull() ?: return emptyList()
        return origins.filter { origin ->
            cookies.getCookie("$origin/api/auth/refresh").orEmpty().contains("REFRESH-$uid=") ||
                cookies.getCookie("$origin/api/").orEmpty().contains("AUTH-$uid=")
        }
    }

    /** The access token currently in the browser's jar, for requests the app makes itself. */
    fun accessToken(origin: String, uid: String): String? = runCatching {
        CookieManager.getInstance().getCookie("$origin/api/").orEmpty().split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("AUTH-$uid=") }
            ?.substringAfter('=')?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun script(uid: String, appVersion: String, body: String) = """
        (async () => {
          const headers = {
            'Accept': 'application/vnd.protonmail.v1+json',
            'x-pm-appversion': ${JSONObject.quote(appVersion)},
            'x-pm-uid': ${JSONObject.quote(uid)}
          };
          const register = () => fetch('/api/vpn/v1/certificate', {
            method: 'POST', credentials: 'include',
            headers: Object.assign({'Content-Type': 'application/json'}, headers),
            body: ${JSONObject.quote(body)}
          });
          try {
            let response = await register();
            if (response.status === 401) {
              const renewal = await fetch('/api/auth/refresh', {method: 'POST', credentials: 'include', headers});
              if (!renewal.ok) {
                AimobixCertificate.done(401, 'renewal HTTP ' + renewal.status + ' ' + (await renewal.text()).slice(0, 160));
                return;
              }
              response = await register();
            }
            AimobixCertificate.done(response.status, await response.text());
          } catch (error) {
            AimobixCertificate.done(0, String(error));
          }
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    suspend fun register(origin: String, uid: String, appVersion: String, body: String): Response? {
        val context = io.aimobix.vpn.AimobixApp.appContextOrNull ?: return null
        val result = CompletableDeferred<Response>()
        var view: WebView? = null
        return try {
            withContext(Dispatchers.Main) {
                view = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    addJavascriptInterface(object {
                        @JavascriptInterface
                        fun done(status: Int, text: String) {
                            result.complete(Response(origin, status, text))
                        }
                    }, "AimobixCertificate")
                    webViewClient = object : WebViewClient() {
                        private var sent = false
                        override fun onPageFinished(webView: WebView, url: String?) {
                            if (sent) return
                            sent = true
                            webView.evaluateJavascript(script(uid, appVersion, body), null)
                        }
                    }
                    // An empty document with the Proton origin: nothing to download first, and no
                    // page policy that could block the two API calls.
                    loadDataWithBaseURL("$origin/", "<html></html>", "text/html", "utf-8", null)
                }
            }
            withTimeoutOrNull(25_000) { result.await() }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                view?.destroy()
                runCatching { CookieManager.getInstance().flush() }
            }
        }
    }
}
