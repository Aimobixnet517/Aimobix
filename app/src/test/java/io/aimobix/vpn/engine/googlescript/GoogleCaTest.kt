package io.aimobix.vpn.engine.googlescript

import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GoogleCaTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun createExportAndReloadWithoutInstallingAProvider() {
        val dir = folder.newFolder()
        val first = GoogleCa.loadOrCreate(dir)
        val der = File(dir, "ca.crt").readBytes()
        val exported = CertificateFactory.getInstance("X.509")
            .generateCertificate(der.inputStream()) as X509Certificate
        exported.checkValidity()
        exported.verify(exported.publicKey)
        assertTrue(exported.basicConstraints >= 0)
        assertTrue(exported.keyUsage[5])
        assertEquals("RSA", exported.publicKey.algorithm)
        assertArrayEquals(first.cert.encoded, der)
        assertArrayEquals(der, GoogleCa.loadOrCreate(dir).cert.encoded)
    }

    @Test fun incompleteMaterialNeverSilentlyReplacesInstalledRoot() {
        val dir = folder.newFolder()
        val cert = GoogleCa.loadOrCreate(dir).cert.encoded
        assertTrue(File(dir, "ca.key").delete())
        assertTrue(runCatching { GoogleCa.loadOrCreate(dir) }.isFailure)
        assertArrayEquals(cert, File(dir, "ca.crt").readBytes())
    }
}
