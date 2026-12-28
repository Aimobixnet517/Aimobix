package io.aimobix.vpn.engine.googlescript

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import io.aimobix.vpn.engine.tor.TorSocksProbe
import java.security.MessageDigest

/** Only the local VPN bridge should be able to consume the user's relay quota. */
internal class RelayBridge(val token: String = RelayScript.newKey()) {
    init { require(Regex("[0-9a-f]{48}").matches(token)) }

    fun attachTo(core: String, port: Int): String {
        require(port in 1..65535)
        require(core.lineSequence().any { it.trim() == "socks5:" })
        require(core.lineSequence().none { it.trim() == "http-relay:" || it.trim() == "..." })
        return core.trimEnd() + "\nhttp-relay:\n  port: $port\n  token: '$token'\n"
    }

    fun authenticate(input: InputStream, output: OutputStream): Boolean {
        val data = DataInputStream(input)
        fun bytes() = ByteArray(data.readUnsignedByte()).also { data.readFully(it) }
        fun reply(a: Int, b: Int) {
            output.write(byteArrayOf(a.toByte(), b.toByte()))
            output.flush()
        }
        if (data.readUnsignedByte() != 5) return false
        if (!bytes().contains(2)) {
            reply(5, 255)
            return false
        }
        reply(5, 2)
        val accepted = data.readUnsignedByte() == 1 &&
            bytes().contentEquals("relay".toByteArray()) &&
            MessageDigest.isEqual(bytes(), token.toByteArray())
        reply(1, if (accepted) 0 else 1)
        return accepted
    }

    fun verifyListener(port: Int) {
        TorSocksProbe.connect(port, "localhost", 80, 3000, "relay", token).close()
    }
}
