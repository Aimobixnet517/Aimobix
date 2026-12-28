package io.aimobix.vpn.engine.googlescript

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import android.util.Base64

/** Outcome of a single relay round-trip. */
sealed class RelayResult(open val detail: String = "") {
    /** Upstream answered: HTTP status, lower-cased headers, decoded body. */
    data class Success(val status: Int, val headers: Map<String, String>, val body: ByteArray) : RelayResult()
    /** The deployment rejected us (bad/missing AUTH_KEY — Code.gs served the decoy or an error JSON). */
    data class AuthFailure(override val detail: String) : RelayResult(detail)
    /** Google reported its quota is exhausted for this script deployment. */
    data class QuotaExhausted(override val detail: String) : RelayResult(detail)
    /** Anything else that went wrong (network, TLS, decoding, unexpected redirect). */
    data class Failure(override val detail: String) : RelayResult(detail)
}

/** HTTPS client for the user's Apps Script web app. */
object RelayClient {
    private val direct = OkHttpClient.Builder()
        .dns(FastGoogleDns)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()

    private fun exchange(client: OkHttpClient, host: String, path: String, payload: ByteArray?,
                         deadline: Long?): Triple<Int, Map<String, String>, ByteArray> {
        val request = Request.Builder().url("https://$host$path")
            .header("Accept", "application/json")
        if (payload != null) request.post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        val call = client.newCall(request.build())
        if (deadline != null) call.timeout().deadlineNanoTime(deadline)
        return call.execute().use { response ->
            val bytes = if (response.isSuccessful) {
                val source = checkNotNull(response.body).source()
                if (source.request(Http1.MAX_BODY + 1)) throw java.net.ProtocolException()
                source.readByteArray()
            } else ByteArray(0)
            Triple(response.code, mapOf("location" to response.header("Location").orEmpty()), bytes)
        }
    }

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
        client: OkHttpClient = direct,
        deadline: Long? = null,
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
                val (status, respHeaders, respBody) = if (googleIp.isEmpty()) {
                    exchange(client, targetHost, path, if (redirects == 0) payload else null, deadline)
                } else frontedHttpExchange(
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

                when (status) {
                    401, 403, in 300..399 -> return RelayResult.Failure(
                        "دسترسی به وب‌اپ رد شد یا تغییر مسیر نامعتبر بود ($status). دسترسی را روی Anyone بگذارید")
                    404, 410 -> return RelayResult.Failure("استقرار پیدا نشد ($status). لینک /exec را بررسی کنید")
                    429 -> return RelayResult.Failure("گوگل موقتاً تعداد درخواست‌ها را محدود کرد (429)")
                    !in 200..299 -> return RelayResult.Failure("خطای وب‌اپ گوگل (HTTP $status)")
                }
                val text = String(respBody, Charsets.UTF_8)
                if (!text.trimStart().startsWith("{")) {
                    return RelayResult.Failure("پاسخ وب‌اپ JSON نبود. نسخهٔ استقرار، مجوز Anyone و اجرای doPost را بررسی کنید")
                }
                val obj = runCatching { JSONObject(text) }.getOrNull()
                    ?: return RelayResult.Failure("پاسخ JSON نامعتبر بود")
                obj.optString("e").takeIf { it.isNotBlank() }?.let { err ->
                    val lower = err.lowercase()
                    return when {
                        lower == "unauthorized" -> RelayResult.AuthFailure("رمز AUTH_KEY با اسکریپت مطابقت ندارد")
                        lower.contains("quota") || lower.contains("too many") || lower.contains("exceeded") ->
                            RelayResult.QuotaExhausted("سقف روزانهٔ گوگل تمام شده است (~۲۰هزار درخواست)")
                        lower == "not configured" -> RelayResult.Failure("رمز نسخهٔ فعال خالی است. در تنظیمات «کپی کد با رمز همین رله» را بزنید و نسخهٔ جدید را Deploy کنید")
                        else -> RelayResult.Failure("اجرای اسکریپت ناموفق بود. بخش Executions گوگل را بررسی کنید")
                    }
                }
                val code = obj.optInt("s", -1)
                if (code !in 100..599) return RelayResult.Failure("کد وضعیت نامعتبر بود")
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
            RelayResult.Failure(when (e) {
                is java.net.UnknownHostException -> "DNS نتوانست آدرس گوگل را پیدا کند"
                is javax.net.ssl.SSLException -> "اتصال امن TLS به گوگل ناموفق بود"
                is java.io.InterruptedIOException -> "زمان پاسخ گوگل تمام شد"
                is java.net.ProtocolException -> "اندازه یا قالب پاسخ گوگل معتبر نبود"
                else -> "ارتباط با رله برقرار نشد (${e.javaClass.simpleName})"
            })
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
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(17),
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
        } finally {
            runCatching { socket?.close() }
            runCatching { raw.close() }
        }
    }

    /** Hash used only by diagnostics for stable relay comparisons. */
    fun shortKey(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
}
