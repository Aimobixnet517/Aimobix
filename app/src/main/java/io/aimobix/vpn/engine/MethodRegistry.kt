package io.aimobix.vpn.engine

import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.engine.dnsscanner.DnsScannerEngine
import io.aimobix.vpn.engine.lantern.LanternEngine
import io.aimobix.vpn.engine.openvpn.TunnelBearEngine
import io.aimobix.vpn.engine.proton.ProtonEngine

/**
 * Central pluggable registry for Aimobix connection methods.
 * To add a new method in the future, implement [VpnMethodEngine] and append it to [engines].
 */
object MethodRegistry {

    private val engines: List<VpnMethodEngine> = listOf(
        LanternEngine(),
        ProtonEngine(),
        TunnelBearEngine(),
        DnsScannerEngine(),
        // Future methods plug in here seamlessly without modifying UI screens.
    )

    val methods: List<VpnMethodDescriptor>
        get() = engines.map { it.descriptor }

    fun engineFor(methodId: String): VpnMethodEngine =
        engines.firstOrNull { it.descriptor.id == methodId } ?: engines.first()

    fun descriptorFor(methodId: String): VpnMethodDescriptor =
        engineFor(methodId).descriptor
}
