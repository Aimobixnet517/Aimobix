package io.aimobix.vpn.engine.lantern

import android.net.Network
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.FileDescriptor
import java.io.IOException

/**
 * Prevents routing loops for sockets opened by the Go core before Android VPN consent
 * or before `VpnService.Builder.establish()` completes.
 *
 * Strategy:
 *  - Try `protect(fd)` first (fast path when tunnel is already prepared).
 *  - Otherwise bind the socket directly to the physical non-VPN network and record its
 *    kernel `(st_dev, st_ino)` identity.
 *  - Right before `establish()`, re-verify and protect every still-open recorded socket
 *    so reused file descriptors are never accidentally protected.
 */
internal class SocketGuard {

    private data class FdIdentity(val device: Long, val inode: Long)

    private val tracked = mutableMapOf<Int, FdIdentity>()

    fun protectOrBind(
        fd: Int,
        protectFd: (Int) -> Boolean,
        physicalNetwork: () -> Network?,
    ) {
        if (protectFd(fd)) return
        synchronized(tracked) {
            if (protectFd(fd)) return
            val net = physicalNetwork()
                ?: throw IOException("No physical non-VPN network available to bind socket $fd")
            ParcelFileDescriptor.fromFd(fd).use { dup ->
                val rawFd = dup.fileDescriptor
                net.bindSocket(rawFd)
                tracked[fd] = statIdentity(rawFd)
            }
        }
    }

    fun <T> establishWithProtectedSockets(
        protectFd: (Int) -> Boolean,
        establish: () -> T,
    ): T = synchronized(tracked) {
        tracked.entries.removeAll { (fd, expected) ->
            drainEntry(fd, expected, protectFd)
        }
        establish()
    }

    fun clear() {
        synchronized(tracked) { tracked.clear() }
    }

    private fun statIdentity(fd: FileDescriptor): FdIdentity {
        val st = Os.fstat(fd)
        return FdIdentity(st.st_dev, st.st_ino)
    }

    private fun drainEntry(
        fd: Int,
        expected: FdIdentity,
        protectFd: (Int) -> Boolean,
    ): Boolean {
        return try {
            ParcelFileDescriptor.fromFd(fd).use { dup ->
                if (statIdentity(dup.fileDescriptor) != expected) {
                    true // FD slot was recycled; safe to drop.
                } else {
                    protectFd(dup.fd)
                }
            }
        } catch (e: IOException) {
            (e.cause as? ErrnoException)?.errno == OsConstants.EBADF
        } catch (e: ErrnoException) {
            e.errno == OsConstants.EBADF
        } catch (t: Throwable) {
            Log.w(TAG, "Socket protection retry failed for fd=$fd", t)
            false
        }
    }

    companion object {
        private const val TAG = "SocketGuard"
    }
}
