package io.aimobix.vpn.engine.tor

import android.app.ActivityManager
import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import kotlinx.coroutines.delay
import net.freehaven.tor.control.TorControlConnection
import org.torproject.jni.TorService
import java.io.File

/**
 * Tor (`:tor`) and its transports (`:torpt`) run outside the app process. Neither native core can
 * be interrupted or safely restarted in place, so a stop ends the whole process: it cannot hang,
 * and a native abort there cannot take the app down.
 */
internal object TorProcess {
    private val SUFFIXES = listOf(":tor", ":torpt")

    /** Returns false if a process was still alive after three seconds. */
    fun kill(context: Context): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        val names = SUFFIXES.map { context.packageName + it }
        repeat(30) {
            val alive = manager.runningAppProcesses.orEmpty().filter { it.processName in names }
            if (alive.isEmpty()) return true
            alive.forEach { Process.killProcess(it.pid) }
            Thread.sleep(100)
        }
        return false
    }

    private fun controlSocket(context: Context) = File(TorService.getTorrc(context).parentFile, "data/ControlSocket")

    /** A socket left by a killed Tor must not be mistaken for the new one. */
    fun removeStaleSocket(context: Context) {
        controlSocket(context).delete()
    }

    suspend fun connectControl(context: Context): TorControlConnection {
        val path = controlSocket(context)
        var failure: Exception? = null
        repeat(150) {
            if (path.exists()) {
                val socket = LocalSocket()
                try {
                    socket.connect(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    val connection = TorControlConnection(socket.inputStream, socket.outputStream)
                    connection.launchThread(true)
                    connection.authenticate(ByteArray(0))
                    return connection
                } catch (e: Exception) {
                    failure = e
                    runCatching { socket.close() }
                }
            }
            delay(100)
        }
        error("Tor did not start: ${failure?.message ?: "no control socket"}")
    }
}
