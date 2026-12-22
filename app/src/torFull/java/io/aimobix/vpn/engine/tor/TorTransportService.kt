package io.aimobix.vpn.engine.tor

import IPtProxy.Controller
import IPtProxy.OnTransportEvents
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.io.File

/**
 * Runs the Go pluggable transports in a separate process from the other Go cores. They are stopped
 * by ending that process (see [TorProcess]).
 */
class TorTransportService : Service() {
    private val active = mutableListOf<String>()

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != START) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESCRIPTOR)
            val output = requireNotNull(reply)
            return try {
                synchronized(this@TorTransportService) {
                    val ports = startTransports(data.readString().orEmpty(), data.readString().orEmpty())
                    output.writeNoException()
                    output.writeInt(ports.size)
                    ports.forEach { (name, port) -> output.writeString(name); output.writeInt(port) }
                }
                true
            } catch (error: Exception) {
                output.writeException(IllegalStateException(error.message ?: "Tor transport service failed"))
                true
            }
        }
    }

    private fun startTransports(lines: String, proxy: String): Map<String, Int> {
        check(active.isEmpty()) { "Tor transports are already running" }
        val bridges = TorBridgeLines.parse(lines)
        val names = bridges.mapNotNull { it.transport }.distinct()
        if (names.isEmpty()) return emptyMap()
        val pt = controller(File(noBackupFilesDir, "tor-pt").apply { mkdirs() }.absolutePath)
        bridges.firstOrNull { it.transport == "snowflake" }?.let { bridge ->
            val args = bridge.torrc.split(' ').mapNotNull { token ->
                val at = token.indexOf('='); if (at > 0) token.substring(0, at) to token.substring(at + 1) else null
            }.toMap()
            pt.snowflakeIceServers = args["ice"].orEmpty()
            pt.snowflakeBrokerUrl = args["url"].orEmpty()
            pt.snowflakeFrontDomains = args["fronts"] ?: args["front"].orEmpty()
            pt.snowflakeAmpCacheUrl = ""
            pt.snowflakeSqsUrl = ""
            pt.snowflakeSqsCreds = ""
        }
        return names.associateWith { name ->
            active.add(name)
            pt.start(name, if (name in PROXIED) proxy else "")
            pt.port(name).toInt().also { require(it in 1..65535) { "$name transport failed to listen" } }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder
    companion object {
        /*
         * One controller for the whole :torpt process. The transports register themselves globally
         * when a controller is created, so a second Controller() returns nil and every later
         * connection fails with "trackGoRef called with Java refnum 41". The service instance is
         * destroyed on disconnect while the process stays alive, so this cannot live in the service.
         */
        private var shared: Controller? = null
        private val events = object : OnTransportEvents {
            override fun connected(name: String?) = Unit
            override fun error(name: String?, error: Exception?) = Unit
            override fun stopped(name: String?, error: Exception?) = Unit
        }

        @Synchronized
        private fun controller(stateDir: String): Controller =
            shared ?: Controller(stateDir, false, false, "ERROR", events).also { shared = it }

        private val PROXIED = setOf("webtunnel", "meek_lite", "snowflake")
        const val DESCRIPTOR = "io.aimobix.vpn.engine.tor.Transport"
        const val START = IBinder.FIRST_CALL_TRANSACTION
    }
}
