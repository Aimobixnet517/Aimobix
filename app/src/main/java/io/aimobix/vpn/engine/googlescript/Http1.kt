package io.aimobix.vpn.engine.googlescript

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder

/**
 * Minimal, dependency-free HTTP/1.x message framing used by the relay client and the
 * loopback MITM proxy. HTTP/2 is never negotiated (ALPN offers http/1.1 only).
 */
internal object Http1 {

    const val MAX_LINE = 16 * 1024
    const val MAX_HEADERS = 100
    const val MAX_BODY = 24L * 1024 * 1024

    data class Message(
        val requestLine: String,
        /** Lower-cased header names -> values (joined with ", "). */
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    /** Read one HTTP/1.x message from [input]. Throws EOFException on a clean EOF before anything was read. */
    fun readMessage(input: InputStream, headOnly: Boolean = false): Message {
        val requestLine = readLine(input) ?: throw EOFException("EOF before request line")
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            headers[name] = headers[name]?.let { "$it, $value" } ?: value
            if (headers.size >= MAX_HEADERS) break
        }
        val body = if (headOnly) ByteArray(0) else readBody(input, headers)
        return Message(requestLine, headers, body)
    }

    fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
        val te = headers["transfer-encoding"]?.lowercase().orEmpty()
        if (te.contains("chunked")) return readChunked(input)
        val len = headers["content-length"]?.trim()?.toLongOrNull() ?: 0L
        if (len <= 0L) return ByteArray(0)
        if (len > MAX_BODY) throw IOException("body too large: $len")
        val out = ByteArray(len.toInt())
        var off = 0
        while (off < len) {
            val n = input.read(out, off, (len - off).toInt())
            if (n < 0) break
            off += n
        }
        return if (off == out.size) out else out.copyOf(off)
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input) ?: break
            val size = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                ?: throw IOException("bad chunk size: $sizeLine")
            if (size == 0L) {
                // Consume trailing headers up to the blank line.
                while (true) {
                    val line = readLine(input) ?: return out.toByteArray()
                    if (line.isEmpty()) return out.toByteArray()
                }
            }
            if (out.size() + size > MAX_BODY) throw IOException("chunked body too large")
            val buf = ByteArray(size.toInt())
            var off = 0L
            while (off < size) {
                val n = input.read(buf, off.toInt(), (size - off).toInt())
                if (n < 0) return out.toByteArray()
                off += n
            }
            out.write(buf)
            readLine(input) // CRLF after chunk
        }
        return out.toByteArray()
    }

    /** Reads one CRLF/LF-terminated line as ISO-8859-1 (header-safe). Returns null at EOF before any byte. */
    fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        var readAny = false
        while (true) {
            val c = input.read()
            if (c < 0) return if (readAny) sb.toString() else null
            readAny = true
            when (c) {
                '\n'.code -> {
                    var s = sb.toString()
                    if (s.endsWith('\r')) s = s.dropLast(1)
                    return s
                }
                else -> {
                    sb.append(c.toChar())
                    if (sb.length > MAX_LINE) throw IOException("line too long")
                }
            }
        }
    }

    fun writeMessage(
        output: OutputStream,
        statusLine: String,
        headers: Map<String, String>,
        body: ByteArray,
        keepAlive: Boolean,
    ) {
        val sb = StringBuilder()
        sb.append(statusLine).append("\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    /** Case-insensitive header lookup by name. */
    fun header(headers: Map<String, String>, name: String): String? =
        headers[name.lowercase()]

    /** Decode a form-encoded query component (utility for tests / diagnostics). */
    fun urlDecode(s: String): String = URLDecoder.decode(s, Charsets.UTF_8.name())
}
