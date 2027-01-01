package io.aimobix.vpn.engine.core

import android.content.Context
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import java.net.InetAddress

/** Only called during tunnel establishment, never for individual packets. */
object IranRoutes {
    private fun load(ctx: Context, kind: String, version: Int) =
        ctx.assets.open("routes/$kind$version.txt").bufferedReader().use { it.readLines() }

    fun exclude(ctx: Context, builder: VpnService.Builder, enabled: Boolean) {
        if (!enabled || Build.VERSION.SDK_INT < 33) return
        for (version in listOf(4, 6)) {
            for (cidr in load(ctx, "exclude", version)) {
                builder.excludeRoute(IpPrefix(InetAddress.getByName(cidr.substringBefore('/')),
                    cidr.substringAfter('/').toInt()))
            }
        }
    }

    fun add(ctx: Context, builder: VpnService.Builder, address: String, prefix: Int, enabled: Boolean) {
        if (!enabled || Build.VERSION.SDK_INT >= 33 || prefix != 0) {
            builder.addRoute(address, prefix)
            return
        }
        for (cidr in load(ctx, "allow", if (':' in address) 6 else 4)) {
            builder.addRoute(cidr.substringBefore('/'), cidr.substringAfter('/').toInt())
        }
    }

    fun full(ctx: Context, builder: VpnService.Builder, enabled: Boolean) {
        add(ctx, builder, "0.0.0.0", 0, enabled)
        add(ctx, builder, "::", 0, enabled)
        exclude(ctx, builder, enabled)
    }

    // Only expand full-tunnel peers. Preserve narrower routes from imported profiles.
    fun wireGuard(ctx: Context, config: String): String {
        val nonLan = io.aimobix.vpn.engine.proton.ProtonConfigBuilder.NON_LAN_ALLOWED_IPS_V4
        return config.lineSequence().joinToString("\n") { line ->
            if (!line.substringBefore('=').trim().equals("AllowedIPs", true)) return@joinToString line
            val ips = line.substringAfter('=').trim()
            val routes = when {
                ips == "$nonLan, 2000::/3" -> load(ctx, "public", 4) + load(ctx, "public", 6)
                else -> ips.split(',').flatMap {
                    when (val route = it.trim()) {
                        "0.0.0.0/0" -> load(ctx, "allow", 4)
                        "::/0" -> load(ctx, "allow", 6)
                        else -> listOf(route)
                    }
                }
            }
            "AllowedIPs = " + routes.joinToString(", ")
        }
    }
}
