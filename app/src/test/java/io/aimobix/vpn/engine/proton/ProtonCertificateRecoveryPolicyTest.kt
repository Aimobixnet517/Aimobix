package io.aimobix.vpn.engine.proton

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtonCertificateRecoveryPolicyTest {
    @Test
    fun onlyExplicitFingerprintConflictTriggersKeyRotation() {
        val message = "ClientPublicKey fingerprint conflict, please regenerate a new key"
        assertTrue(ProtonCertificateRecoveryPolicy.isFingerprintConflict(409, 2500, message))
        assertFalse(ProtonCertificateRecoveryPolicy.isFingerprintConflict(401, 2500, message))
        assertFalse(ProtonCertificateRecoveryPolicy.isFingerprintConflict(409, 2501, message))
        assertFalse(ProtonCertificateRecoveryPolicy.isFingerprintConflict(409, 2500, "another conflict"))
        assertFalse(ProtonCertificateRecoveryPolicy.isFingerprintConflict(409, 0, ""))
    }
}
