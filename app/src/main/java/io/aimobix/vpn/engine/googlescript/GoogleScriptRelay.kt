package io.aimobix.vpn.engine.googlescript

import android.content.Context
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import android.util.Base64

/** Outcome of a single relay round-trip. */
sealed class RelayResult {
    /** Upstream answered: HTTP status, lower-cased headers, decoded body. */
    data class Success(val status: Int, val headers: Map<String, String>, val body: ByteArray) : RelayResult()
    /** The deployment rejected us (bad/missing AUTH_KEY — Code.gs served the decoy or an error JSON). */
    data class AuthFailure(val detail: String) : RelayResult()
    /** Google reported its quota is exhausted for this script deployment. */
    data class QuotaExhausted(val detail: String) : RelayResult()
    /** Anything else that went wrong (network, TLS, decoding, unexpected redirect). */
    data class Failure(val detail: String) : RelayResult()
}

/**
 * Low-level client for one's own Google Apps Script relay deployment.
 *
 * The ISP's DPI sees a TLS session to `googleIp` carrying SNI `frontDomain` (a name Google's
 * frontend serves with a valid Google certificate). Inside the encrypted stream the HTTP request
 * addresses the Apps Script web app by `Host: script.google.com`, which Google's frontend routes
 * to the user's own deployment. The relay executes the request inside Google's network and
 * returns the response as `{ s, h, b }` with the body base64-encoded.
 *
 * Nothing here is copied from any third-party implementation; only the public protocol shape
 * (JSON envelope) is shared with the reference works that document it.
 */
object RelayClient {

    /** Probe endpoint relayed by the "Test relay" button — tiny, always-on, HTTP 204. */
    const val PROBE_TARGET = "https://www.gstatic.com/generate_204"

    /** How many times to chase the script.google.com -> script.googleusercontent.com redirect. */
    private const val MAX_REDIRECTS = 2

    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 40_000

    /**
     * Relay one HTTP request through a relay deployment.
     *
     * @param googleIp the Google edge address to dial (fronting), e.g. from the scanned pool.
     * @param sni the cover domain used as TLS SNI (a Google domain with a valid Google cert).
     */
    fun relay(
        relay: GoogleScriptRelay,
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
        googleIp: String,
        sni: String,
    ): RelayResult {
        return try {
            val json = JSONObject().apply {
                put("k", relay.authKey)
                put("m", method.uppercase())
                put("u", url)
                put("h", JSONObject(headers))
                if (body != null && body.isNotEmpty()) {
                    put("b", Base64.encodeToString(body, Base64.NO_WRAP))
                }
            }
            val payload = json.toString().toByteArray(Charsets.UTF_8)
            var targetHost = "script.google.com"
            var path = "/macros/s/${relay.deploymentId}/exec"
            var redirects = 0
            while (true) {
                val (status, respHeaders, respBody) = frontedHttpExchange(
                    ip = googleIp,
                    sni = sni,
                    method = if (redirects == 0) "POST" else "GET",
                    hostHeader = targetHost,
                    path = path,
                    headers = if (redirects > 0) mapOf("Accept" to "application/json") else mapOf(
                        "Content-Type" to "application/json; charset=utf-8",
                        "Accept" to "application/json",
                        "User-Agent" to "Aimobix-GoogleScript/1.1",
                    ),
                    body = if (redirects == 0) payload else ByteArray(0),
                ) ?: return RelayResult.Failure("پاسخی از سرور دریافت نشد")

                // ContentService returns a one-use URL for the result. Fetch it
                // without replaying the deployment key or the original operation.
                if (status in 300..399 && redirects < MAX_REDIRECTS) {
                    val uri = respHeaders["location"]?.let { runCatching { URI(it) }.getOrNull() }
                    if (uri != null && uri.scheme == "https" && uri.userInfo == null &&
                        (uri.port == -1 || uri.port == 443) &&
                        uri.host == "script.googleusercontent.com"
                    ) {
                        targetHost = uri.host
                        path = buildString {
                            append(if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath)
                            if (!uri.rawQuery.isNullOrEmpty()) append('?').append(uri.rawQuery)
                        }
                        redirects++
                        continue
                    }
                }

                val text = String(respBody, Charsets.UTF_8)
                val trimmed = text.trimStart()
                if (!trimmed.startsWith("{")) {
                    // Apps Script serves an HTML shell (sign-in / script-not-found) instead of JSON.
                    return when {
                        status == 404 -> RelayResult.Failure("استقرار پیدا نشد (۴۰۴) — شناسهٔ Deployment را بررسی کنید")
                        status == 401 || status == 403 -> RelayResult.AuthFailure("دسترسی رد شد ($status)")
                        else -> RelayResult.Failure("پاسخ غیرمنتظره ($status): ${trimmed.take(140)}")
                    }
                }
                val obj = runCatching { JSONObject(text) }.getOrNull()
                    ?: return RelayResult.Failure("پاسخ JSON نامعتبر بود")
                obj.optString("e").takeIf { it.isNotBlank() }?.let { err ->
                    val lower = err.lowercase()
                    return when {
                        lower.contains("unauthorized") -> RelayResult.AuthFailure("رمز AUTH_KEY با اسکریپت مطابقت ندارد")
                        lower.contains("quota") || lower.contains("too many") || lower.contains("exceeded") ->
                            RelayResult.QuotaExhausted("سقف روزانهٔ گوگل تمام شده است (~۲۰هزار درخواست)")
                        else -> RelayResult.Failure(err.take(200))
                    }
                }
                val code = obj.optInt("s", -1)
                if (code <= 0) return RelayResult.Failure("کد وضعیت نامعتبر: ${obj.optString("s")}")
                val upstreamHeaders = LinkedHashMap<String, String>()
                obj.optJSONObject("h")?.let { h ->
                    for (key in h.keys()) upstreamHeaders[key.lowercase()] = h.optString(key)
                }
                val bodyB64 = obj.optString("b", "")
                val upstreamBody = if (bodyB64.isBlank()) ByteArray(0)
                    else runCatching { Base64.decode(bodyB64, Base64.DEFAULT) }.getOrNull()
                    ?: return RelayResult.Failure("بدنهٔ پاسخ قابل رمزگشایی نبود")
                return RelayResult.Success(code, upstreamHeaders, upstreamBody)
            }
            @Suppress("UNREACHABLE_CODE")
            RelayResult.Failure("حلقهٔ ریدایرکت بیش از حد طولانی شد")
        } catch (e: Exception) {
            RelayResult.Failure("ارتباط با رله برقرار نشد: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Convenience: plain GET probe used by the preflight "Test relay" button. */
    fun probe(
        context: Context,
        relay: GoogleScriptRelay,
        googleIp: String,
        sni: String,
    ): RelayResult = relay(
        relay = relay,
        method = "GET",
        url = PROBE_TARGET,
        headers = emptyMap(),
        body = null,
        googleIp = googleIp,
        sni = sni,
    ).let { result ->
        if (result is RelayResult.Success && result.status != 204)
            RelayResult.Failure("پاسخ غیرمنتظره در تست رله: HTTP ${result.status}")
        else result
    }

    /**
     * One HTTPS exchange over a fronting socket: TLS to [ip]:443 with SNI=[sni] (certificate
     * checked against the system trust store + hostname verification for [sni]), then a raw
     * HTTP/1.1 request with [hostHeader] as the Host. Returns (status, headers, body) or null
     * on I/O failure.
     */
    internal fun frontedHttpExchange(
        ip: String,
        sni: String,
        method: String,
        hostHeader: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): Triple<Int, Map<String, String>, ByteArray>? {
        val raw = java.net.Socket()
        var socket: javax.net.ssl.SSLSocket? = null
        return try {
            // Android's public TLS socket factory: SNI must be pinned to the cover
            // domain (not the IP) before the handshake.
            // Dial with explicit timeout — createSocket(host, port) has no connect timeout.
            raw.connect(java.net.InetSocketAddress(ip, 443), CONNECT_TIMEOUT_MS)
            val factory = javax.net.ssl.SSLContext.getDefault().socketFactory
            socket = (factory.createSocket(raw, ip, 443, true) as javax.net.ssl.SSLSocket).apply {
                soTimeout = READ_TIMEOUT_MS
                val params = sslParameters
                params.serverNames = listOf(javax.net.ssl.SNIHostName(sni))
                sslParameters = params
                startHandshake()
            }
            if (!javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
                    .verify(sni, socket.session)
            ) {
                return null
            }
            val out = socket.outputStream
            val sb = StringBuilder()
            sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            sb.append("Host: ").append(hostHeader).append("\r\n")
            for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
            sb.append("Content-Length: ").append(body.size).append("\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            out.flush()

            val input = socket.inputStream.buffered()
            val response = Http1.readMessage(input)
            val parts = response.requestLine.split(' ', limit = 3)
            val status = parts.getOrNull(1)?.toIntOrNull() ?: return null
            Triple(status, response.headers, response.body)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
            runCatching { raw.close() }
        }
    }

    /** Hash used only by diagnostics for stable relay comparisons. */
    fun shortKey(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
}
