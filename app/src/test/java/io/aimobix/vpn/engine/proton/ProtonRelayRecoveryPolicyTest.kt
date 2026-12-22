package io.aimobix.vpn.engine.proton

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtonRelayRecoveryPolicyTest {

    @Test
    fun unansweredPathSurvivesUntilWireGuardCanRetransmitItsInitiation() {
        val firstInitAtMs = 1_000L
        val retransmitAtMs = firstInitAtMs + ProtonRelayRecoveryPolicy.WG_HANDSHAKE_RETRY_INTERVAL_MS

        // A 4-second timeout dropped these racers just before WireGuard's next initiation.
        assertFalse(ProtonRelayRecoveryPolicy.isHandshakeSilent(firstInitAtMs, retransmitAtMs))
        assertTrue(
            ProtonRelayRecoveryPolicy.HANDSHAKE_SILENCE_TIMEOUT_MS >
                ProtonRelayRecoveryPolicy.WG_HANDSHAKE_RETRY_INTERVAL_MS,
        )
    }

    @Test
    fun recordedTwoInitiationsWithoutRxKeepTheSecondPathAliveThroughVerification() {
        val verifyStartedAtMs = 0L
        val firstInitAtMs = 1_000L
        val secondInitAtMs = firstInitAtMs + ProtonRelayRecoveryPolicy.WG_HANDSHAKE_RETRY_INTERVAL_MS
        val verifyDeadlineMs = verifyStartedAtMs + ProtonRelayRecoveryPolicy.RELAY_VERIFY_TIMEOUT_MS

        // The recorded no-Rx run sent two initiations, then closed the relay as a replacement UDP
        // path became usable. Keep the original path through the retry and leave a reply window.
        assertTrue(verifyDeadlineMs - secondInitAtMs >= 1_000L)
        assertFalse(ProtonRelayRecoveryPolicy.isHandshakeSilent(secondInitAtMs, verifyDeadlineMs))
        assertFalse(
            ProtonRelayRecoveryPolicy.isHandshakeSilent(
                secondInitAtMs,
                secondInitAtMs + ProtonRelayRecoveryPolicy.HANDSHAKE_SILENCE_TIMEOUT_MS - 1L,
            ),
        )
        assertTrue(
            ProtonRelayRecoveryPolicy.isHandshakeSilent(
                secondInitAtMs,
                secondInitAtMs + ProtonRelayRecoveryPolicy.HANDSHAKE_SILENCE_TIMEOUT_MS,
            ),
        )
    }

    @Test
    fun missingOrFutureInitiationTimestampIsNotTreatedAsStalled() {
        assertFalse(ProtonRelayRecoveryPolicy.isHandshakeSilent(0L, 50_000L))
        assertFalse(ProtonRelayRecoveryPolicy.isHandshakeSilent(10_000L, 9_999L))
    }
}
