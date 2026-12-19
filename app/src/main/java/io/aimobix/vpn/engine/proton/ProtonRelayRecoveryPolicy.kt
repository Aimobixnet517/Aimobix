package io.aimobix.vpn.engine.proton

/**
 * Timing shared by the relay liveness checks and Proton's initial handshake verification.
 * WireGuard retries an unanswered handshake initiation on a roughly five-second cadence. A
 * relay must not declare the path dead before that retransmission has a chance to use it.
 */
internal object ProtonRelayRecoveryPolicy {
    const val WG_HANDSHAKE_RETRY_INTERVAL_MS = 5_000L
    const val HANDSHAKE_SILENCE_TIMEOUT_MS = WG_HANDSHAKE_RETRY_INTERVAL_MS + 3_000L
    const val RELAY_VERIFY_TIMEOUT_MS = WG_HANDSHAKE_RETRY_INTERVAL_MS + 2_500L

    fun isHandshakeSilent(lastInitSentMs: Long, nowMs: Long): Boolean =
        lastInitSentMs > 0L &&
            nowMs >= lastInitSentMs &&
            nowMs - lastInitSentMs >= HANDSHAKE_SILENCE_TIMEOUT_MS
}
