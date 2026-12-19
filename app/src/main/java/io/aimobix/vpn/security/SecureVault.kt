package io.aimobix.vpn.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore AES-256-GCM vault (zero external dependencies, API 24–36).
 *  - Master key lives strictly inside Android's TEE / StrongBox (`AndroidKeyStore`).
 *  - Encrypts Proton session tokens, WireGuard private keys, OpenVPN credentials, certificates,
 *    and custom imported `.conf`/`.ovpn` payloads on disk.
 *  - Transparently decrypts legacy plaintext values so upgrades migrate seamlessly without logout.
 *  - Redacts secrets from memory & disk logs automatically.
 */
object SecureVault {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "aimobix_master_vault_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val ENC_PREFIX = "enc1:"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    private val REDACT_PATTERNS = listOf(
        Regex("""(AUTH-[A-Za-z0-9_\-]+=*)[^\s;,"']+""", RegexOption.IGNORE_CASE) to "$1[REDACTED]",
        Regex("""(Session-Id=)[^\s;,"']+""", RegexOption.IGNORE_CASE) to "$1[REDACTED]",
        Regex("""(PrivateKey\s*=\s*)\S+""", RegexOption.IGNORE_CASE) to "$1[REDACTED]",
        Regex("""(Password\s*[:=]\s*)\S+""", RegexOption.IGNORE_CASE) to "$1[REDACTED]",
        Regex("""(Bearer\s+)[A-Za-z0-9\-_.~+/]+=*""", RegexOption.IGNORE_CASE) to "$1[REDACTED]",
        Regex("""(x-pm-uid\s*[:=]\s*)\S+""", RegexOption.IGNORE_CASE) to "$1[REDACTED]",
    )

    @Volatile
    private var cachedKey: SecretKey? = null

    private fun getOrCreateKey(): SecretKey? {
        cachedKey?.let { return it }
        return synchronized(this) {
            cachedKey?.let { return@synchronized it }
            runCatching {
                val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
                if (existing != null) {
                    cachedKey = existing
                    return@runCatching existing
                }
                val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                val specBuilder = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { specBuilder.setUnlockedDeviceRequired(false) }
                }
                gen.init(specBuilder.build())
                gen.generateKey().also { cachedKey = it }
            }.getOrNull()
        }
    }

    /** Encrypts [plain] using AES-256-GCM; returns empty string if [plain] is empty. */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        if (plain.startsWith(ENC_PREFIX)) return plain
        val key = getOrCreateKey() ?: return plain
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteBuffer.allocate(iv.size + ct.size)
                .put(iv)
                .put(ct)
                .array()
            ENC_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrDefault(plain)
    }

    /** Decrypts values written by [encrypt]; passes legacy plaintext through unchanged. */
    fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(ENC_PREFIX)) return stored
        val key = getOrCreateKey() ?: return ""
        return runCatching {
            val raw = Base64.decode(stored.removePrefix(ENC_PREFIX), Base64.NO_WRAP)
            if (raw.size <= GCM_IV_LEN) return@runCatching ""
            val iv = raw.copyOfRange(0, GCM_IV_LEN)
            val ct = raw.copyOfRange(GCM_IV_LEN, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun isEncrypted(value: String): Boolean = value.startsWith(ENC_PREFIX)

    /** Restricts a private file strictly to the app's own Linux UID (`0600`). */
    fun restrictFilePermissions(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
            file.setExecutable(false, false)
        }
    }

    /** Scrubs tokens, cookies, WireGuard private keys, and passwords from log lines. */
    fun redactSensitive(input: String): String {
        var out = input
        for ((pattern, replacement) in REDACT_PATTERNS) {
            if (pattern.containsMatchIn(out)) {
                out = pattern.replace(out, replacement)
            }
        }
        return out
    }
}
