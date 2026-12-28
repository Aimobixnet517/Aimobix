package io.aimobix.vpn

import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.model.AppSettings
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

    @Test fun runtimePolicyDoesNotChangeSavedSettingsOnMethodSwitch() {
        val saved = AppSettings(blockAds = true, excludedPackages = setOf("app.example"),
            dnsConfig = DnsConfig(mode = DnsMode.IPV4, presetId = "saved"))
        val limited = MethodCapabilities(false, false, false, true, false, supportsCustomIpDns = false)
        val full = MethodCapabilities(true, true, true, true, true)
        val effective = limited.effectivePolicy(saved)
        assertEquals(false, effective.blockAds)
        assertEquals(DnsMode.AUTO, effective.dnsConfig.mode)
        assertEquals(saved.excludedPackages, effective.excludedPackages)
        assertEquals(emptySet<String>(), limited.copy(supportsSplitTunnel = false).effectivePolicy(saved).excludedPackages)
        assertEquals(saved.toPolicy(), full.effectivePolicy(saved))
    }
}
