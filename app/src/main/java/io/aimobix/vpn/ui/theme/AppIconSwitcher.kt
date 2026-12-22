package io.aimobix.vpn.ui.theme

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Dynamically swaps the Android launcher icon via `<activity-alias>` components declared in
 * `AndroidManifest.xml` so the app icon outside the app matches the chosen in-app theme!
 */
object AppIconSwitcher {

    private val ICON_ALIAS_MAP = buildMap {
        put("amber", "io.aimobix.vpn.LauncherAmber")
        put("emerald", "io.aimobix.vpn.LauncherEmerald")
        put("ocean", "io.aimobix.vpn.LauncherOcean")
        put("violet", "io.aimobix.vpn.LauncherViolet")
        put("rose", "io.aimobix.vpn.LauncherRose")
        put("sunset", "io.aimobix.vpn.LauncherSunset")
        put("mono", "io.aimobix.vpn.LauncherMono")
        // Dense 15° hue grid (hue000..hue345): every custom color maps within 7.5°
        // of the chosen hue so the launcher icon always matches the picked color.
        // Locale.ROOT is CRITICAL: localized digits (Persian/Arabic system locales)
        // would build component names that do not exist in the manifest and the
        // switch would silently fall back / fail.
        var h = 0
        while (h < 360) {
            val nnn = "%03d".format(java.util.Locale.ROOT, h)
            put("hue$nnn", "io.aimobix.vpn.LauncherHue$nnn")
            h += 15
        }
    }

    fun applyIconForPalette(context: Context, palette: AimobixThemePalette) {
        val targetKey = if (palette.iconKey in ICON_ALIAS_MAP) palette.iconKey else "amber"
        val targetClass = ICON_ALIAS_MAP.getValue(targetKey)
        val pm = context.packageManager
        val pkg = context.packageName

        // Enable target alias FIRST so Android always keeps a valid launcher component.
        val targetEnabled = runCatching {
            val targetComp = ComponentName(pkg, targetClass)
            if (pm.getComponentEnabledSetting(targetComp) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                pm.setComponentEnabledSetting(
                    targetComp,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }.isSuccess
        var disabledCount = 0
        for ((key, className) in ICON_ALIAS_MAP) {
            if (key == targetKey) continue
            val ok = runCatching {
                val comp = ComponentName(pkg, className)
                val state = pm.getComponentEnabledSetting(comp)
                if (state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    pm.setComponentEnabledSetting(
                        comp,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    )
                }
            }.isSuccess
            if (ok) disabledCount++
        }
        io.aimobix.vpn.service.AppLog.info(
            io.aimobix.vpn.model.LogCategory.APP,
            "Launcher icon -> $targetKey (enabled=$targetEnabled, disabled=$disabledCount/${ICON_ALIAS_MAP.size - 1})",
        )
    }
}
