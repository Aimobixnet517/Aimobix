package io.aimobix.vpn.engine.proton

import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyPair
import net.i2p.crypto.eddsa.EdDSAPrivateKey
import net.i2p.crypto.eddsa.EdDSAPublicKey
import net.i2p.crypto.eddsa.KeyPairGenerator
import java.security.MessageDigest
import java.util.Base64

/**
 * Generates Proton-compatible Ed25519 certificate identities and derives the exact matching
 * WireGuard X25519 keypair required by Proton VPN servers.
 *
 * Protocol specification (verified against `ProtonVPN/android-app` `CertificateRepository.kt`):
 *  1. Generate an Ed25519 keypair (pure Java `net.i2p.crypto:eddsa:0.3.0`, API 24–36, no native .so).
 *  2. Register its RFC 8410/7468 X.509 SubjectPublicKeyInfo PEM (`ClientPublicKeyMode = "EC"`)
 *     with `POST /api/vpn/v1/certificate`.
 *  3. Derive the WireGuard X25519 private key from the 32-byte Ed25519 seed via:
 *       `h = SHA-512(seed)[0..31]; h[0] &= 248; h[31] &= 127; h[31] |= 64`
 *     (matches Proton's `gopenpgp/ed25519.KeyPair.toX25519Base64()` byte-for-byte).
 */
object ProtonCrypto {

    data class ProtonIdentity(
        val ed25519SeedBase64: String,
        val ed25519PublicPem: String,
        val wgPrivateKeyBase64: String,
        val wgPublicKeyBase64: String,
    )

    fun generateIdentity(): ProtonIdentity {
        val kp = KeyPairGenerator().generateKeyPair()
        val priv = kp.private as EdDSAPrivateKey
        val pub = kp.public as EdDSAPublicKey
        val seed = priv.seed.copyOf(32)
        val spkiDer = pub.encoded
        val b64Encoder = Base64.getEncoder()
        val seedB64 = b64Encoder.encodeToString(seed)
        val pemBody = b64Encoder.encodeToString(spkiDer).chunked(64).joinToString("\n")
        val pubPem = "-----BEGIN PUBLIC KEY-----\n$pemBody\n-----END PUBLIC KEY-----"
        val wgPair = deriveWireGuardKeyPair(seed)
        return ProtonIdentity(
            ed25519SeedBase64 = seedB64,
            ed25519PublicPem = pubPem,
            wgPrivateKeyBase64 = wgPair.privateKey.toBase64(),
            wgPublicKeyBase64 = wgPair.publicKey.toBase64(),
        )
    }

    /** Derives the exact WireGuard Curve25519 keypair from a 32-byte Ed25519 seed (RFC 7748 / SHA-512 clamp). */
    fun deriveWireGuardKeyPair(ed25519Seed32: ByteArray): KeyPair {
        val sha512 = MessageDigest.getInstance("SHA-512").digest(ed25519Seed32)
        val clamped = sha512.copyOfRange(0, 32)
        clamped[0] = (clamped[0].toInt() and 248).toByte()
        clamped[31] = ((clamped[31].toInt() and 127) or 64).toByte()
        return KeyPair(Key.fromBytes(clamped))
    }

    /** Verifies whether [pem] looks like a valid X.509 SubjectPublicKeyInfo PEM accepted by Proton. */
    fun isValidSpkiPem(pem: String): Boolean =
        pem.contains("BEGIN PUBLIC KEY") && pem.contains("END PUBLIC KEY") && pem.length >= 90
}
