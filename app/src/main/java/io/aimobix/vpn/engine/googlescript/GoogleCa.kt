package io.aimobix.vpn.engine.googlescript

import android.content.Context
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.ContentSigner
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.File
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.security.auth.x500.X500Principal

/**
 * Local certificate authority used by the MITM proxy. Google Apps Script cannot tunnel raw
 * TCP, so HTTPS through the relay must be terminated here and re-encrypted per HTTP request.
 * The user installs this CA once (Settings → Security → Install a certificate → CA certificate);
 * every HTTPS site then presents a valid certificate signed by it.
 *
 * Key material lives in the app's private storage; nothing leaves the device.
 */
object GoogleCa {

    const val CA_COMMON_NAME = "Aimobix Relay CA"
    private const val CA_VALIDITY_DAYS = 3650L
    private const val LEAF_VALIDITY_DAYS = 397L

    private val secureRandom = SecureRandom()
    // Private instance — used DIRECTLY by BC machinery (never looked up by name), so the
    // stripped preinstalled "BC" cannot interfere.
    private val bcProvider = BouncyCastleProvider()
    private val sslContexts = ConcurrentHashMap<String, SSLContext>()

    @Volatile private var cachedCa: CaMaterial? = null

    data class CaMaterial(val cert: X509Certificate, val keyPair: KeyPair)

    private fun readMaterial(certFile: File, keyFile: File): CaMaterial {
        // Restore owner read access for legacy files, without changing any other permissions.
        if (!certFile.canRead()) certFile.setReadable(true, true)
        if (!keyFile.canRead()) keyFile.setReadable(true, true)
        val cert = loadCertificate(certFile)
        cert.checkValidity()
        require(cert.basicConstraints >= 0 && cert.keyUsage?.getOrNull(5) == true)
        cert.verify(cert.publicKey, bcProvider)
        val key = loadPrivateKey(keyFile)
        require((key as java.security.interfaces.RSAPrivateKey).modulus ==
            (cert.publicKey as java.security.interfaces.RSAPublicKey).modulus)
        return CaMaterial(cert, KeyPair(cert.publicKey, key))
    }

    /** Create or load the app's local CA. Thread-safe. */
    fun ca(context: Context): CaMaterial {
        cachedCa?.let { return it }
        synchronized(this) {
            cachedCa?.let { return it }
            val dir = File(context.applicationContext.filesDir, "gst-ca").apply { mkdirs() }
            val certFile = File(dir, "ca.crt")
            val keyFile = File(dir, "ca.key")
            if (certFile.exists() || keyFile.exists()) {
                // Never silently replace a root the user may already have installed.
                return readMaterial(certFile, keyFile).also { cachedCa = it }
            }
            val keyPairGenerator = KeyPairGenerator.getInstance("RSA", bcProvider)
            keyPairGenerator.initialize(2048, secureRandom)
            val keyPair = keyPairGenerator.generateKeyPair()
            val now = System.currentTimeMillis()
            val name = X500Principal("CN=$CA_COMMON_NAME")
            val builder = JcaX509v3CertificateBuilder(
                name,
                BigInteger(128, secureRandom),
                Date(now - 60_000),
                Date(now + CA_VALIDITY_DAYS * 86_400_000L),
                name,
                keyPair.public,
            )
            builder.addExtension(org.bouncycastle.asn1.x509.Extension.basicConstraints, true, BasicConstraints(true))
            builder.addExtension(
                org.bouncycastle.asn1.x509.Extension.keyUsage,
                true,
                KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign),
            )
            val signer = JcaContentSignerBuilder("SHA256withRSA").setProvider(bcProvider).build(keyPair.private)
            val holder: X509CertificateHolder = builder.build(signer)
            val cert = JcaX509CertificateConverter().setProvider(bcProvider).getCertificate(holder)
            try {
                keyFile.writeBytes(keyPair.private.encoded)
                certFile.writeBytes(cert.encoded)
            } catch (e: java.io.IOException) {
                keyFile.delete()
                certFile.delete()
                throw e
            }
            val material = CaMaterial(cert, keyPair)
            cachedCa = material
            return material
        }
    }

    /** SSLContext that serves a leaf certificate for [host] signed by the local CA. */
    fun serverContext(context: Context, host: String): SSLContext {
        sslContexts[host]?.let { return it }
        synchronized(sslContexts) {
            sslContexts[host]?.let { return it }
            val caMaterial = ca(context)
            val leafKeys = KeyPairGenerator.getInstance("RSA", bcProvider)
                .apply { initialize(2048, secureRandom) }
                .generateKeyPair()
            val now = System.currentTimeMillis()
            val issuer = caMaterial.cert.subjectX500Principal
            val subject = X500Principal("CN=${host.take(64)}")
            val builder = JcaX509v3CertificateBuilder(
                issuer,
                BigInteger(128, secureRandom),
                Date(now - 60_000),
                Date(now + LEAF_VALIDITY_DAYS * 86_400_000L),
                subject,
                leafKeys.public,
            )
            val isIp = parseIpv4Literal(host) != null || ':' in host
            val san = GeneralNames(
                if (isIp) GeneralName(GeneralName.iPAddress, host) else GeneralName(GeneralName.dNSName, host),
            )
            builder.addExtension(org.bouncycastle.asn1.x509.Extension.subjectAlternativeName, false, san)
            builder.addExtension(org.bouncycastle.asn1.x509.Extension.basicConstraints, true, BasicConstraints(false))
            builder.addExtension(
                org.bouncycastle.asn1.x509.Extension.keyUsage,
                true,
                KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment),
            )
            builder.addExtension(
                org.bouncycastle.asn1.x509.Extension.extendedKeyUsage,
                false,
                ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth),
            )
            val signer: ContentSigner = JcaContentSignerBuilder("SHA256withRSA")
                .setProvider(bcProvider)
                .build(caMaterial.keyPair.private)
            val leafHolder = builder.build(signer)
            val leaf = JcaX509CertificateConverter().setProvider(bcProvider).getCertificate(leafHolder)
            val chain = arrayOf<Certificate>(leaf, caMaterial.cert)
            val keyStore = KeyStore.getInstance("PKCS12")
            keyStore.load(null, null)
            keyStore.setKeyEntry("leaf", leafKeys.private, CharArray(0), chain)
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(keyStore, CharArray(0))
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(kmf.keyManagers, null, secureRandom)
            sslContexts[host] = ctx
            return ctx
        }
    }

    /** Dotted-quad literals only (never DNS). Returns the 4 address bytes or null. */
    private fun parseIpv4Literal(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    /** Installation is checked by certificate identity, independently of app TLS policy. */
    @Synchronized
    fun describeHealth(context: Context): String {
        val dir = File(context.applicationContext.filesDir, "gst-ca")
        val certFile = File(dir, "ca.crt")
        val keyFile = File(dir, "ca.key")
        if (!certFile.exists() && !keyFile.exists()) {
            return "گواهی ساخته نشده است. برای ساخت، خروجی گواهی را بزنید."
        }
        val cert = try {
            readMaterial(certFile, keyFile).cert
        } catch (e: Exception) {
            return "فایل گواهی یا کلید معتبر نیست. تاریخ گوشی را بررسی کنید و در صورت نیاز گواهی را بازسازی کنید."
        }
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            .joinToString(":") { "%02X".format(it.toInt() and 255) }
        val status = try {
            val store = KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }
            val alias = store.getCertificateAlias(cert)
            if (alias != null && store.getCertificate(alias)?.encoded?.contentEquals(cert.encoded) == true)
                "✅ همین گواهی در گوشی نصب است. پذیرش آن به برنامه مقصد بستگی دارد."
            else "⚠️ این گواهی در فهرست گواهی‌های گوشی پیدا نشد."
        } catch (e: Exception) {
            "وضعیت نصب قابل بررسی نیست. اثر انگشت را با تنظیمات امنیت گوشی مقایسه کنید."
        }
        return "$status\nSHA-256  $fingerprint"
    }

    /** Only used after explicit confirmation for broken local material. */
    @Synchronized
    fun resetDamaged(context: Context) {
        val dir = File(context.applicationContext.filesDir, "gst-ca")
        val cert = File(dir, "ca.crt")
        val key = File(dir, "ca.key")
        if (runCatching { readMaterial(cert, key) }.isSuccess) return
        for (file in listOf(cert, key)) check(!file.exists() || file.delete())
        cachedCa = null
        sslContexts.clear()
    }

    /** PEM text of the CA certificate — what the user installs into the system. */
    fun caPem(context: Context): String {
        val cert = ca(context).cert
        return buildString {
            append("-----BEGIN CERTIFICATE-----\n")
            val b64 = android.util.Base64.encodeToString(cert.encoded, android.util.Base64.NO_WRAP)
            b64.chunked(64).forEach { append(it).append('\n') }
            append("-----END CERTIFICATE-----\n")
        }
    }

    private fun loadCertificate(file: File): X509Certificate {
        val cf = java.security.cert.CertificateFactory.getInstance("X.509")
        file.inputStream().use { return cf.generateCertificate(it) as X509Certificate }
    }

    private fun loadPrivateKey(file: File): java.security.PrivateKey {
        val spec = java.security.spec.PKCS8EncodedKeySpec(file.readBytes())
        return java.security.KeyFactory.getInstance("RSA", bcProvider).generatePrivate(spec)
    }
}
