package io.aimobix.vpn.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import io.aimobix.vpn.engine.GamingAppsDetector
import io.aimobix.vpn.engine.IranianAppsDetector
import io.aimobix.vpn.model.InstalledAppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Play-Protect-safe installed app enumerator for Split Tunneling & Gaming Mode.
 * Queries ONLY launchable user apps via `<queries>` (`ACTION_MAIN` + `CATEGORY_LAUNCHER`),
 * avoiding the sensitive `QUERY_ALL_PACKAGES` permission altogether.
 */
object InstalledAppsRepository {

    private val iconCache = ConcurrentHashMap<String, Bitmap>()

    @Volatile
    private var cachedApps: List<InstalledAppInfo>? = null

    suspend fun loadApps(context: Context, forceReload: Boolean = false): List<InstalledAppInfo> =
        withContext(Dispatchers.IO) {
            if (!forceReload) {
                cachedApps?.let { return@withContext it }
            }
            val pm = context.packageManager
            val selfPkg = context.packageName
            val queryIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(
                        queryIntent,
                        PackageManager.ResolveInfoFlags.of(0L),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(queryIntent, 0)
                }
            }.getOrDefault(emptyList())

            val seen = HashSet<String>()
            val out = ArrayList<InstalledAppInfo>(resolved.size)
            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                if (pkg == selfPkg || !seen.add(pkg)) continue
                val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg).trim().ifEmpty { pkg }
                val isIr = IranianAppsDetector.isIranianApp(pkg, label)
                val hasGameCat = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    ai.applicationInfo?.category == ApplicationInfo.CATEGORY_GAME
                val isGame = GamingAppsDetector.isGameApp(pkg, label, hasGameCat)
                out.add(InstalledAppInfo(packageName = pkg, label = label, isIranian = isIr, isGame = isGame))
            }

            val sorted = out.sortedWith(
                compareBy<InstalledAppInfo>({ it.label.lowercase() }, { it.packageName })
            )
            cachedApps = sorted
            sorted
        }

    fun detectIranianPackages(apps: List<InstalledAppInfo>): Set<String> =
        apps.filter { it.isIranian }.map { it.packageName }.toSet()

    fun detectGamePackages(apps: List<InstalledAppInfo>): Set<String> =
        apps.filter { it.isGame }.map { it.packageName }.toSet()

    fun loadIconBitmap(context: Context, packageName: String, sizePx: Int = 72): Bitmap? {
        iconCache[packageName]?.let { return it }
        return runCatching {
            val drawable = context.packageManager.getApplicationIcon(packageName)
            val bmp = drawableToBitmap(drawable, sizePx)
            iconCache[packageName] = bmp
            bmp
        }.getOrNull()
    }

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return Bitmap.createScaledBitmap(drawable.bitmap, sizePx, sizePx, true)
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bitmap
    }
}
