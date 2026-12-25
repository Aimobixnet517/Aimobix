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
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog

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
    private const val BC_PROVIDER = BouncyCastleProvider.PROVIDER_NAME

    private val secureRandom = SecureRandom()
    private val sslContexts = ConcurrentHashMap<String, SSLContext>()

    @Volatile private var cachedCa: CaMaterial? = null

    data class CaMaterial(val cert: X509Certificate, val keyPair: KeyPair)

    /**
     * Android ships a stripped "BC" provider that has no SHA256withRSA signer usable from
     * BouncyCastle's JcaContentSignerBuilder. Because both providers share the name "BC", a
     * plain insertProviderAt does NOT shadow it — lookups kept resolving to the stripped one,
     * which is why certificate creation crashed on-device. Remove the stripped provider by
     * name first, then install our full one at position 1.
     */
    fun ensureProvider() {
        synchronized(this) {
            val existing = java.security.Security.getProvider(BC_PROVIDER)
            if (existing is BouncyCastleProvider) return
            // Unregister the stripped built-in (any name match) and install our full BC.
            java.security.Security.removeProvider(BC_PROVIDER)
            check(java.security.Security.insertProviderAt(BouncyCastleProvider(), 1) == 1) {
                "could not register BouncyCastle provider"
            }
            val after = java.security.Security.getProvider(BC_PROVIDER)
            check(after is BouncyCastleProvider) {
                "BouncyCastle shadow check failed — provider is ${after?.javaClass?.name}"
            }
        }
    }

    /** Create or load the app's local CA. Thread-safe. */
    fun ca(context: Context): CaMaterial {
        cachedCa?.let { return it }
        synchronized(this) {
            cachedCa?.let { return it }
            ensureProvider()
            val dir = File(context.applicationContext.filesDir, "gst-ca").apply { mkdirs() }
            val certFile = File(dir, "ca.crt")
            val keyFile = File(dir, "ca.key")
            if (certFile.isFile && keyFile.isFile) {
                runCatching {
                    val cert = loadCertificate(certFile)
                    val key = loadPrivateKey(keyFile)
                    val material = CaMaterial(cert, KeyPair(cert.publicKey, key))
                    cachedCa = material
                    return material
                }
                // A previous build locked the key file with mode 000 — unlink both and mint fresh.
                certFile.delete()
                keyFile.delete()
                AppLog.warn(LogCategory.APP, "Relay CA files were unreadable and were deleted; a fresh CA will be generated — the user must install it again")
            }
            val keyPairGenerator = KeyPairGenerator.getInstance("RSA", BC_PROVIDER)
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
            val signer = JcaContentSignerBuilder("SHA256withRSA").setProvider(BC_PROVIDER).build(keyPair.private)
            val holder: X509CertificateHolder = builder.build(signer)
            val cert = JcaX509CertificateConverter().setProvider(BC_PROVIDER).getCertificate(holder)
            // Overwrite whatever is on disk (unlink works even on the old mode-000 files).
            certFile.delete()
            keyFile.delete()
            certFile.writeBytes(cert.encoded)
            keyFile.writeBytes(keyPair.private.encoded) // PKCS#8
            keyFile.setReadable(true, true) // owner-only readable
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
            ensureProvider()
            val leafKeys = KeyPairGenerator.getInstance("RSA", BC_PROVIDER)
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
                .setProvider(BC_PROVIDER)
                .build(caMaterial.keyPair.private)
            val leafHolder = builder.build(signer)
            val leaf = JcaX509CertificateConverter().setProvider(BC_PROVIDER).getCertificate(leafHolder)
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

    /** Host used exclusively by the self-check; never served to users. */
    const val CANARY_DOMAIN = "ca.aimobix.local"

    /**
     * Live proof that the user store trusts our CA: a loopback TLS handshake in which the
     * client uses the app's default trust for the canary domain (network_security_config
     * grants user-CA trust for exactly this name and nothing else).
     */
    fun checkSystemTrust(context: Context): Boolean {
        ensureProvider()
        var server: java.net.ServerSocket? = null
        var clientSocket: javax.net.ssl.SSLSocket? = null
        return try {
            val srv = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
            server = srv
            val serverThread = Thread {
                runCatching {
                    val accepted = srv.accept()
                    val ctx = serverContext(context, CANARY_DOMAIN)
                    val sslServer = ctx.socketFactory
                        .createSocket(accepted, CANARY_DOMAIN, srv.localPort, true) as javax.net.ssl.SSLSocket
                    sslServer.useClientMode = false
                    sslServer.startHandshake()
                    runCatching { sslServer.close() }
                }.onFailure {
                    AppLog.warn(LogCategory.APP, "CA self-check: server side failed: ${it.message ?: it.javaClass.simpleName}")
                }
                runCatching { srv.close() }
            }
            serverThread.isDaemon = true
            serverThread.start()

            val raw = java.net.Socket()
            raw.connect(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), srv.localPort), 3000)
            raw.soTimeout = 5000
            val client = (javax.net.ssl.SSLContext.getDefault().socketFactory
                .createSocket(raw, CANARY_DOMAIN, srv.localPort, true) as javax.net.ssl.SSLSocket).apply {
                soTimeout = 5000
                val params = sslParameters
                params.serverNames = listOf(javax.net.ssl.SNIHostName(CANARY_DOMAIN))
                sslParameters = params
                startHandshake()
            }
            clientSocket = client
            runCatching { client.close() }
            serverThread.join(2000)
            true
        } catch (e: Exception) {
            runCatching { clientSocket?.close() }
            false
        } finally {
            runCatching { server?.close() }
        }
    }

    /** One Persian status line for the settings panel. */
    fun describeHealth(context: Context): String {
        val dir = File(context.applicationContext.filesDir, "gst-ca")
        val certFile = File(dir, "ca.crt")
        val keyFile = File(dir, "ca.key")
        if (!certFile.isFile || !keyFile.isFile) {
            return "گواهی CA ساخته نشده — «خروجی گواهی» را بزن تا ساخته شود"
        }
        val filesOk = runCatching {
            val cert = loadCertificate(certFile)
            cert.checkValidity()
        }.isSuccess
        if (!filesOk) {
            return "فایل‌های گواهی خراب‌اند — برنامه نسخهٔ تازه می‌سازد؛ باید دوباره نصب کنی"
        }
        return if (checkSystemTrust(context)) {
            "✅ گواهی CA روی این گوشی نصب است و کار می‌کند"
        } else {
            "⚠️ گواهی CA نصب نشده یا حذف شده — «خروجی گواهی» را بزن و از تنظیمات گوشی نصبش کن"
        }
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
        return java.security.KeyFactory.getInstance("RSA", BC_PROVIDER).generatePrivate(spec)
    }
}
