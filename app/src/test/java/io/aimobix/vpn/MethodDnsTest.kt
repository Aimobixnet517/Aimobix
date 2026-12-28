package io.aimobix.vpn

import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.model.DnsConfig
import io.aimobix.vpn.model.DnsMode
import org.junit.Assert.assertEquals
import org.junit.Test

class MethodDnsTest {
    @Test fun switchingMethodsPreservesSavedDnsAndFiltersUnsupportedModes() {
        val numeric = MethodCapabilities(false, false, true, true, true)
        val synthetic = numeric.copy(supportsCustomIpDns = false)
        val full = numeric.copy(supportsEncryptedDns = true)
        for (mode in DnsMode.entries) {
            val saved = DnsConfig(mode = mode, presetId = "saved")
            assertEquals(if (mode == DnsMode.AUTO) saved else DnsConfig(), synthetic.effectiveDns(saved))
            val encrypted = mode == DnsMode.DOT || mode == DnsMode.DOH
            assertEquals(if (encrypted) DnsConfig() else saved, numeric.effectiveDns(saved))
            assertEquals(saved, full.effectiveDns(saved))
        }
    }
}
