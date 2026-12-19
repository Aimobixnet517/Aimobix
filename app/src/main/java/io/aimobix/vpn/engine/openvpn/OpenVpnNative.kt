package io.aimobix.vpn.engine.openvpn

/**
 * JNI surface for the native OpenVPN 3 core (libaimobix_openvpn.so) and the
 * callback contract the native bridge uses to drive Android's VpnService.Builder.
 *
 * Threading: [nativeRun] blocks for the whole session and every callback is
 * invoked on that same thread (guaranteed by OpenVPN3). [nativeStop] may be
 * called from any thread and touches no JNI state.
 */
object OpenVpnNative {

    init {
        System.loadLibrary("aimobix_openvpn")
    }

    /**
     * Runs one full OpenVPN session (eval → creds → connect) until disconnect.
     * Returns 0 on a clean disconnect, non-zero on setup/connect failure.
     * Session outcome details arrive through [OpenVpnTunnelCallback.onEvent].
     */
    external fun nativeRun(
        config: String,
        username: String,
        password: String,
        callback: OpenVpnTunnelCallback,
        compressionMode: String,
    ): Int

    /** Requests the active session to stop; safe from any thread. */
    external fun nativeStop()
}

/**
 * Callbacks from the native OpenVPN3 bridge. All methods are invoked on the
 * thread inside [OpenVpnNative.nativeRun]; implementations must be fast and
 * must never throw (the native side clears pending exceptions and fails safe).
 */
interface OpenVpnTunnelCallback {
    /** A new TunBuilder session starts; reset any accumulated TUN state. */
    fun tunNew(): Boolean

    fun tunAddAddress(address: String, prefixLength: Int, ipv6: Boolean): Boolean

    fun tunAddRoute(address: String, prefixLength: Int, ipv6: Boolean): Boolean

    /** Server pushed redirect-gateway; add default routes for the requested families. */
    fun tunRerouteGw(ipv4: Boolean, ipv6: Boolean): Boolean

    fun tunSetMtu(mtu: Int): Boolean

    /** DNS servers/search domains pushed by the profile (plain IP strings). */
    fun tunSetDns(servers: Array<String>, searchDomains: Array<String>): Boolean

    /** Apply the accumulated configuration and establish the TUN; returns the fd or -1. */
    fun tunEstablish(): Int

    fun tunTeardown(disconnect: Boolean)

    /** Protect the transport socket from looping back into the tunnel. */
    fun socketProtect(fd: Int): Boolean

    fun onEvent(name: String, error: Boolean, fatal: Boolean, info: String)

    fun onLog(line: String)
}
