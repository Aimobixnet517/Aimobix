package io.aimobix.vpn

import io.aimobix.vpn.engine.proton.ProtonSession
import io.aimobix.vpn.engine.proton.certificateOptions
import io.aimobix.vpn.model.ProtonSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CertificateOptionsTest {
    @Test fun onlyCertificateFeaturesOrExpiryRequireReissue() {
        val options = ProtonSettings()
        val registered = ProtonSession(
            clientPrivateKey = "fixture", clientPublicKey = "fixture",
            ed25519SeedBase64 = "fixture", ed25519PublicPem = "BEGIN PUBLIC KEY",
            certRegistered = true, requestedCertOptions = options.certificateOptions(),
        )
        assertFalse(registered.needsCertificate(options))
        assertFalse(registered.needsCertificate(options.copy(mtuOverride = 1340)))
        assertTrue(registered.needsCertificate(options.copy(netShieldLevel = 0)))
        assertTrue(registered.needsCertificate(options.copy(moderateNat = !options.moderateNat)))
        assertTrue(registered.needsCertificate(options.copy(vpnAccelerator = !options.vpnAccelerator)))
        assertTrue(registered.copy(certExpiresAtEpochMs = 1L).needsCertificate(options))
    }
}
