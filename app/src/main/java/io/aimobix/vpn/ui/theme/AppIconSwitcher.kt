package io.aimobix.vpn.ui.theme

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Dynamically swaps the Android launcher icon via `<activity-alias>` components declared in
 * `AndroidManifest.xml` so the app icon outside the app matches the chosen in-app theme!
 */
object AppIconSwitcher {

    private val ICON_ALIAS_MAP = mapOf(
        "amber" to "io.aimobix.vpn.LauncherAmber",
        "emerald" to "io.aimobix.vpn.LauncherEmerald",
        "ocean" to "io.aimobix.vpn.LauncherOcean",
        "violet" to "io.aimobix.vpn.LauncherViolet",
        "rose" to "io.aimobix.vpn.LauncherRose",
        "sunset" to "io.aimobix.vpn.LauncherSunset",
        "mono" to "io.aimobix.vpn.LauncherMono",
    )

    fun applyIconForPalette(context: Context, palette: AimobixThemePalette) {
        val targetKey = if (palette.iconKey in ICON_ALIAS_MAP) palette.iconKey else "amber"
        val targetClass = ICON_ALIAS_MAP.getValue(targetKey)
        val pm = context.packageManager
        val pkg = context.packageName

        // Enable target alias FIRST so Android always keeps a valid launcher component.
        runCatching {
            val targetComp = ComponentName(pkg, targetClass)
            if (pm.getComponentEnabledSetting(targetComp) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                pm.setComponentEnabledSetting(
                    targetComp,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
        for ((key, className) in ICON_ALIAS_MAP) {
            if (key == targetKey) continue
            runCatching {
                val comp = ComponentName(pkg, className)
                val state = pm.getComponentEnabledSetting(comp)
                if (state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    pm.setComponentEnabledSetting(
                        comp,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    )
                }
            }
        }
    }
}
