package io.aimobix.vpn.engine.googlescript

import java.security.SecureRandom

internal object RelayScript {
    private const val MARKER = "var AUTH_KEY = '';"

    fun newKey(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    fun render(source: String, key: String): String {
        require(key.isNotBlank() && key != "CHANGE_ME_TO_A_STRONG_SECRET")
        require(source.lineSequence().first() == MARKER)
        // Encode special characters as JS escapes, including line separators and quotes.
        val encoded = buildString {
            for (c in key) {
                if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "_-") append(c)
                else append("\\u").append(c.code.toString(16).padStart(4, '0'))
            }
        }
        return "var AUTH_KEY = '$encoded';" + source.removePrefix(MARKER)
    }
}
