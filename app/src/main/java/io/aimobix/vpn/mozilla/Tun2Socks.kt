package io.aimobix.vpn.mozilla

import android.os.ParcelFileDescriptor

/**
 * JNI bridge to the hev-socks5-tunnel native library: reads the TUN device we
 * establish and carries every TCP connection and UDP flow to the SOCKS5 endpoint
 * exposed by the bundled Mozilla core.
 *
 * The native library binds its methods to these exact names when it
 * loads (`-DPKGNAME=io/aimobix/vpn/mozilla -DCLSNAME=Tun2Socks` in
 * hev-socks5-tunnel/build.gradle.kts) — renaming them breaks the bridge, hence
 * the proguard keep rules in app/proguard-rules.pro.
 */
object Tun2Socks {
    init {
        System.loadLibrary("hev-socks5-tunnel")
    }

    // Names and descriptors must match hev-jni.c's RegisterNatives table exactly.
    private external fun TProxyStartService(configPath: String, fd: Int): Boolean
    private external fun TProxyStopService(): Boolean
    private external fun TProxyIsRunning(): Boolean
    private external fun TProxyGetStats(): LongArray

    val running: Boolean
        get() = TProxyIsRunning()

    /** Packet and byte counters: tx packets, tx bytes, rx packets, rx bytes. */
    val stats: LongArray
        get() = TProxyGetStats()

    fun start(configPath: String, tun: ParcelFileDescriptor): Boolean =
        TProxyStartService(configPath, tun.fd)

    fun stop(): Boolean = TProxyStopService()
}
