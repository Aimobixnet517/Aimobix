package io.aimobix.vpn

import io.aimobix.vpn.engine.LanternEngine
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.service.VpnStateBus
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
}
