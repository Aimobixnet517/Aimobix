package io.aimobix.vpn.engine

import io.aimobix.vpn.model.VpnMethodDescriptor

/**
 * Central registry feeding Aimobix's linear left-to-down Methods Ribbon.
 * New methods added by the owner can be appended here in order.
 */
object MethodRegistry {

    private val lantern = LanternEngine()

    val methods: List<VpnMethodDescriptor> = listOf(
        lantern.descriptor,
    )

    fun engineFor(methodId: String): VpnMethodEngine = when (methodId) {
        LanternEngine.ID -> lantern
        else -> lantern
    }

    fun descriptorFor(methodId: String): VpnMethodDescriptor =
        methods.firstOrNull { it.id == methodId } ?: methods.first()
}
