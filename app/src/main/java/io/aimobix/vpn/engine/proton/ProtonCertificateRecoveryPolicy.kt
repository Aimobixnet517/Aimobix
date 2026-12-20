package io.aimobix.vpn.engine.proton

/** Only the explicit duplicate public-key error warrants creating a new identity. */
internal object ProtonCertificateRecoveryPolicy {
    fun isFingerprintConflict(httpStatus: Int, apiCode: Int, message: String): Boolean =
        httpStatus == 409 && apiCode == 2500 &&
            message.contains("ClientPublicKey fingerprint conflict", ignoreCase = true)
}
