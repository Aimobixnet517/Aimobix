package io.aimobix.vpn.service

import io.aimobix.vpn.model.ServerConfigItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnStateBusTest {

    @Test
    fun `active config tag survives connect publication and clears on disconnect`() {
        VpnStateBus.setConnecting("proton", "Starting…")
        VpnStateBus.updateActiveConfigTag("proton_NL-FREE-129")
        VpnStateBus.setConnected("proton", "Netherlands")

        assertEquals("proton_NL-FREE-129", VpnStateBus.state.value.activeConfigTag)

        VpnStateBus.setDisconnected()
        assertEquals("", VpnStateBus.state.value.activeConfigTag)
    }

    @Test
    fun `protocol-scoped testing marks only the requested config rows`() {
        val method = "unit-probe-${System.nanoTime()}"
        VpnStateBus.updateServerConfigs(
            listOf(
                ServerConfigItem(tag = "wg"),
                ServerConfigItem(tag = "udp"),
                ServerConfigItem(tag = "tcp"),
            ),
            methodId = method,
        )

        VpnStateBus.setTestingConfigs(true, method, emptySet())
        assertTrue(VpnStateBus.testingConfigsByMethod.value[method] == true)
        assertTrue(VpnStateBus.configsSnapshot(method).none { it.isTesting })

        VpnStateBus.setTestingConfigs(true, method, setOf("wg"))
        val duringProbe = VpnStateBus.configsSnapshot(method).associateBy { it.tag }
        assertTrue(duringProbe.getValue("wg").isTesting)
        assertFalse(duringProbe.getValue("udp").isTesting)
        assertFalse(duringProbe.getValue("tcp").isTesting)
        assertTrue(VpnStateBus.testingConfigsByMethod.value[method] == true)

        VpnStateBus.setTestingConfigs(false, method, setOf("wg"))
        assertTrue(VpnStateBus.configsSnapshot(method).none { it.isTesting })
        assertFalse(VpnStateBus.testingConfigsByMethod.value[method] == true)
        VpnStateBus.updateServerConfigs(emptyList(), methodId = method)
    }

    @Test
    fun `config selection and test state stay within their engine`() {
        val methodA = "unit-engine-a-${System.nanoTime()}"
        val methodB = "unit-engine-b-${System.nanoTime()}"
        val a = ServerConfigItem(tag = "shared", isSelected = true)
        val b = ServerConfigItem(tag = "shared", isSelected = true)

        VpnStateBus.updateServerConfigs(listOf(a), selectedTag = a.tag, methodId = methodA)
        VpnStateBus.updateServerConfigs(listOf(b), selectedTag = b.tag, methodId = methodB)
        VpnStateBus.setSelectedConfigTag("not-in-b", methodB)
        VpnStateBus.updateServerConfig(methodA, a.copy(delayMs = 43))

        assertEquals(43, VpnStateBus.configsSnapshot(methodA).single().delayMs)
        assertEquals(0, VpnStateBus.configsSnapshot(methodB).single().delayMs)
        assertTrue(VpnStateBus.configsSnapshot(methodA).single().isSelected)
        assertFalse(VpnStateBus.configsSnapshot(methodB).single().isSelected)
        assertEquals("shared", VpnStateBus.selectedConfigTagsByMethod.value[methodA])
        assertEquals("not-in-b", VpnStateBus.selectedConfigTagsByMethod.value[methodB])
        assertEquals(listOf(b.copy(isSelected = false)), VpnStateBus.serverConfigs.value)

        VpnStateBus.setTestingConfigs(true, methodA)
        assertTrue(VpnStateBus.configsSnapshot(methodA).single().isTesting)
        assertFalse(VpnStateBus.configsSnapshot(methodB).single().isTesting)
        assertTrue(VpnStateBus.testingConfigsByMethod.value[methodA] == true)
        assertFalse(VpnStateBus.testingConfigsByMethod.value[methodB] == true)
        assertFalse(VpnStateBus.serverConfigs.value.single().isTesting)

        VpnStateBus.setTestingConfigs(false, methodA)
        VpnStateBus.setSingleServerTesting("shared", true, methodA)
        assertTrue(VpnStateBus.configsSnapshot(methodA).single().isTesting)
        assertFalse(VpnStateBus.configsSnapshot(methodB).single().isTesting)
        assertEquals(setOf("shared"), VpnStateBus.testingServerTagsByMethod.value[methodA])
        assertTrue(VpnStateBus.testingServerTagsByMethod.value[methodB].orEmpty().isEmpty())

        VpnStateBus.setSingleServerTesting("shared", false, methodA)
        VpnStateBus.updateServerConfigs(emptyList())
    }
}
