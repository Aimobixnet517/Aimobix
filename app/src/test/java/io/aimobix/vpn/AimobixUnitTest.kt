package io.aimobix.vpn

import io.aimobix.vpn.engine.EngineStartGate
import io.aimobix.vpn.engine.LanternEngine
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.SpeedConfigProfile
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AimobixUnitTest {

    @Test
    fun methodRegistry_startsWithLantern() {
        assertTrue(MethodRegistry.methods.isNotEmpty())
        assertEquals(LanternEngine.ID, MethodRegistry.methods.first().id)
        assertEquals("Lantern", MethodRegistry.descriptorFor(LanternEngine.ID).nameEn)
    }

    @Test
    fun appLanguage_defaultsToPersianRtl() {
        assertEquals(AppLanguage.FA, AppLanguage.fromCode(null))
        assertEquals(AppLanguage.FA, AppLanguage.fromCode("unknown"))
        assertTrue(AppLanguage.FA.isRtl)
        assertFalse(AppLanguage.EN.isRtl)
    }

    @Test
    fun vpnStateBus_emitsIpRefreshSignalOnConnectAndDisconnect() {
        val before = VpnStateBus.ipRefreshSignal.value
        VpnStateBus.setConnected(LanternEngine.ID, "Frankfurt — DE")
        assertEquals(ConnectionPhase.CONNECTED, VpnStateBus.state.value.phase)
        assertEquals(before + 1L, VpnStateBus.ipRefreshSignal.value)

        VpnStateBus.setDisconnected()
        assertEquals(ConnectionPhase.DISCONNECTED, VpnStateBus.state.value.phase)
        assertEquals(before + 2L, VpnStateBus.ipRefreshSignal.value)
    }

    @Test
    fun speedConfigProfile_sanitizesDnsServersAndMtu() {
        val cleaned = SpeedConfigProfile.sanitizeDnsServers(
            listOf("", "127.0.0.1", "::1", "fe80::1%wlan0", "fe80::2", "1.1.1.1", "1.1.1.1", "8.8.4.4")
        )
        assertEquals(listOf("1.1.1.1", "8.8.4.4"), cleaned)

        val fallback = SpeedConfigProfile.sanitizeDnsServers(listOf("127.0.0.53", "fe80::1%rmnet0"))
        assertEquals(SpeedConfigProfile.FALLBACK_DNS, fallback)

        assertEquals(SpeedConfigProfile.OPTIMAL_LOCAL_MTU, SpeedConfigProfile.resolveTunMtu(0))
        assertEquals(SpeedConfigProfile.OPTIMAL_LOCAL_MTU, SpeedConfigProfile.resolveTunMtu(9000))
        assertEquals(1420, SpeedConfigProfile.resolveTunMtu(1420))
    }

    @Test
    fun speedConfigProfile_upgradeResetOnlyAfterUpdate() {
        assertFalse(SpeedConfigProfile.needsUpgradeReset(1000L, 1000L, Long.MIN_VALUE))
        assertTrue(SpeedConfigProfile.needsUpgradeReset(1000L, 2000L, 1000L))
        assertFalse(SpeedConfigProfile.needsUpgradeReset(1000L, 2000L, 2000L))
        assertEquals("11.0.1-beta.4", SpeedConfigProfile.resolveEngineClientVersion("v11.0.1-beta.4"))
        assertEquals("11.0.0", SpeedConfigProfile.resolveEngineClientVersion("11.0.0"))
        assertEquals("11.0.0", SpeedConfigProfile.resolveEngineClientVersion(""))
        assertEquals("11.0.0", SpeedConfigProfile.resolveEngineClientVersion("invalid"))
    }

    @Test
    fun engineStartGate_stopPreventsStalePublishAndRejectsDuplicateStart() = runBlocking {
        val gate = EngineStartGate(Dispatchers.Default)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var stalePublished = false
        var duplicateDeclined: EngineStartGate.DeclineReason? = null

        val first = launch {
            gate.runStart { session ->
                entered.complete(Unit)
                release.await()
                stalePublished = session.publishIfCurrent { }
            }
        }
        entered.await()

        val secondAccepted = gate.runStart(
            onDeclined = { duplicateDeclined = it },
        ) { }
        assertFalse(secondAccepted)
        assertEquals(EngineStartGate.DeclineReason.BUSY, duplicateDeclined)

        var stopped = false
        val stopper = launch {
            gate.runStop { stopped = true }
        }
        release.complete(Unit)
        first.join()
        stopper.join()

        assertFalse(stalePublished)
        assertTrue(stopped)
    }

    @Test
    fun connectTraceRecordsCapsAndFormatsSteps() {
        ConnectTrace.clear()
        ConnectTrace.setWarmUpSummary("radiance=ready cachedConfig=false servers=0")
        ConnectTrace.startAttempt("Tap A")
        for (i in 1..45) {
            ConnectTrace.record("step-$i")
        }
        val list = ConnectTrace.entries.value
        assertEquals(36, list.size)
        assertTrue(list.last().endsWith("step-45"))
        assertTrue(list.first().contains("ms "))
        assertEquals("step-45", ConnectTrace.lastStep.value)
        assertTrue(ConnectTrace.formattedReport(includeLanternLogs = false).contains("step-45"))

        val tmpRoot = java.nio.file.Files.createTempDirectory("aimobix-trace-test").toFile()
        try {
            val logDir = java.io.File(tmpRoot, ".lantern/logs").apply { mkdirs() }
            java.io.File(logDir, "lantern.log").writeText(
                listOf(
                    "INFO startup ok",
                    "WARN kindling smart dialer timeout host=df.getiantem.org",
                    "ERROR Failed to create new user status=403",
                    "INFO heartbeat",
                ).joinToString("\n")
            )
            ConnectTrace.attachStorage(tmpRoot, tmpRoot)
            val highlights = ConnectTrace.refreshErrorDiagnostics()
            assertTrue(highlights.contains("lantern.log"))
            assertTrue(highlights.contains("df.getiantem.org"))
            assertTrue(highlights.contains("403"))
        } finally {
            tmpRoot.deleteRecursively()
        }
        ConnectTrace.clear()
        assertTrue(ConnectTrace.entries.value.isEmpty())
        assertEquals("", ConnectTrace.errorDiagnostics.value)
    }
}
