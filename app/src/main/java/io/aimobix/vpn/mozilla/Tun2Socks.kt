package io.aimobix.vpn.mozilla

import android.os.ParcelFileDescriptor

/**
 * JNI bridge to the hev-socks5-tunnel native library: reads the TUN device we
 * establish and carries every TCP connection and UDP flow to the SOCKS5 endpoint
 * exposed by the arman-vpn Mozilla core (`core/mobile`).
 *
 * The native library binds its methods to these exact static names when it
 * loads (`-DPKGNAME=io/aimobix.vpn.mozilla -DCLSNAME=Tun2Socks` in
 * hev-socks5-tunnel/build.gradle.kts) — renaming them breaks the bridge, hence
 * the proguard keep rules in app/proguard-rules.pro.
 */
object Tun2Socks {
    init {
        System.loadLibrary("hev-socks5-tunnel")
    }

    private external fun tProxyStartService(s: String): Boolean
    private external fun tProxyStopService()
    private external fun tProxyIsRunning(): Boolean
    private external fun tProxyGetStats(): Long

    val configPath: String = "hev_socks5_tunnel.cfg"
    val running: Boolean
        get() = tProxyIsRunning()

    val stats: Long
        get() = tProxyGetStats()

    fun start(configPath: String, tun: ParcelFileDescriptor): Boolean {
        val fd = tun.fd
        return tProxyStartService(configPath + "|" + fd)
    }

    fun stop(): Boolean {
        tProxyStopService()
        return true
    }

    fun ended(): Long {
        return tProxyGetStats()
    }
}
