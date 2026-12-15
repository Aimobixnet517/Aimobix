package io.aimobix.vpn.engine

import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.IpPrefix
import android.net.LinkAddress
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import lantern.io.libbox.BridgeOptions
import lantern.io.libbox.BridgeSession
import lantern.io.libbox.ConnectionOwner
import lantern.io.libbox.ExchangeContext
import lantern.io.libbox.InterfaceUpdateListener
import lantern.io.libbox.Libbox
import lantern.io.libbox.LocalDNSTransport
import lantern.io.libbox.NeighborUpdateListener
import lantern.io.libbox.NetworkInterfaceIterator
import lantern.io.libbox.Notification
import lantern.io.libbox.PlatformUser
import lantern.io.libbox.ShellSession
import lantern.io.libbox.StringIterator
import lantern.io.libbox.TunOptions
import lantern.io.libbox.WIFIState
import lantern.io.utils.PlatformInterface
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/**
 * Clean Aimobix implementation of Lantern's `utils.PlatformInterface` bound directly to
 * Android's `VpnService`. Zero UI dependency and minimal permission usage.
 */
class LanternPlatformAdapter(
    private val vpnService: VpnService,
    private val createBuilder: () -> VpnService.Builder,
    private val onRestartRequested: () -> Unit,
    private val onClosedByCore: () -> Unit,
) : PlatformInterface {

    private val connectivity: ConnectivityManager =
        vpnService.getSystemService(ConnectivityManager::class.java)

    @Volatile
    private var tunFd: ParcelFileDescriptor? = null

    @Synchronized
    fun closeTun() {
        runCatching { tunFd?.close() }
        tunFd = null
    }

    override fun localDNSTransport(): LocalDNSTransport = AimobixLocalResolver

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun useProcFS(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    override fun autoDetectInterfaceControl(fd: Int) {
        vpnService.protect(fd)
    }

    override fun openTun(tunOptions: TunOptions): Int {
        val builder = createBuilder()
            .setSession("Aimobix")
            .setMtu(tunOptions.mtu)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val v4 = tunOptions.inet4Address
        while (v4.hasNext()) {
            val addr = v4.next()
            builder.addAddress(addr.address(), addr.prefix())
        }

        val v6 = tunOptions.inet6Address
        while (v6.hasNext()) {
            val addr = v6.next()
            builder.addAddress(addr.address(), addr.prefix())
        }

        if (tunOptions.autoRoute) {
            if (tunOptions.dnsMode.value != Libbox.DNSModeDisabled) {
                val dns = tunOptions.dnsServerAddress
                while (dns.hasNext()) {
                    builder.addDnsServer(dns.next())
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val r4 = tunOptions.inet4RouteAddress
                if (r4.hasNext()) {
                    while (r4.hasNext()) {
                        val p = r4.next()
                        builder.addRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                    }
                } else {
                    builder.addRoute("0.0.0.0", 0)
                }
                val r6 = tunOptions.inet6RouteAddress
                while (r6.hasNext()) {
                    val p = r6.next()
                    builder.addRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                }
            } else {
                builder.addRoute("0.0.0.0", 0)
            }
        }

        // Prevent routing loops by keeping Aimobix itself outside the tunnel.
        runCatching { builder.addDisallowedApplication(vpnService.packageName) }

        closeTun()
        val pfd = builder.establish() ?: error("VPN permission is not prepared or was revoked")
        tunFd = pfd
        return pfd.fd
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner {
        val uid = connectivity.getConnectionOwnerUid(
            ipProtocol,
            InetSocketAddress(sourceAddress, sourcePort),
            InetSocketAddress(destinationAddress, destinationPort),
        )
        if (uid == Process.INVALID_UID) error("Connection owner not found")
        val pkgs = vpnService.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        return ConnectionOwner().apply {
            userId = uid
            userName = pkgs.firstOrNull().orEmpty()
            setAndroidPackageNames(SimpleStringIterator(pkgs.iterator()))
        }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        DefaultNetworkMonitor.startInterfaceMonitor(listener)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        DefaultNetworkMonitor.stopInterfaceMonitor()
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val netInterfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())
        val out = mutableListOf<lantern.io.libbox.NetworkInterface>()

        for (network in connectivity.allNetworks) {
            val lp = connectivity.getLinkProperties(network) ?: continue
            val caps = connectivity.getNetworkCapabilities(network) ?: continue
            val name = lp.interfaceName ?: continue
            val ni = netInterfaces.firstOrNull { it.name == name }

            runCatching {
                val box = lantern.io.libbox.NetworkInterface()
                box.name = name
                box.index = ni?.index ?: Os.if_nametoindex(name)
                box.mtu = ni?.mtu ?: lp.mtu.takeIf { it > 0 } ?: 1500
                box.dnsServer = SimpleStringIterator(lp.dnsServers.mapNotNull { it.hostAddress }.iterator())
                box.gateway = SimpleStringIterator(
                    lp.routes.mapNotNull { it.gateway }
                        .filterNot { it.isAnyLocalAddress }
                        .mapNotNull { it.hostAddress }
                        .iterator()
                )
                box.type = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
                val prefixes = ni?.interfaceAddresses?.map { it.toPrefix() }
                    ?: lp.linkAddresses.map { it.toPrefix() }
                box.addresses = SimpleStringIterator(prefixes.iterator())
                var flags = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                } else {
                    0
                }
                flags = flags or OsConstants.IFF_MULTICAST
                box.flags = flags
                box.metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                out.add(box)
            }
        }
        return SimpleInterfaceIterator(out.iterator())
    }

    override fun underNetworkExtension(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun clearDNSCache() {}
    override fun readWIFIState(): WIFIState? = null
    override fun registerMyInterface(name: String?) {}
    override fun sendNotification(notification: Notification?) {}
    override fun cancelNotification(identifier: String?, typeID: Int) {}
    override fun restartService() = onRestartRequested()
    override fun postServiceClose() {
        closeTun()
        onClosedByCore()
    }

    override fun startNeighborMonitor(listener: NeighborUpdateListener?) {
        throw UnsupportedOperationException("neighbor monitor not supported")
    }
    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() {
        throw UnsupportedOperationException("platform shell not supported")
    }
    override fun openShellSession(
        user: PlatformUser?,
        command: String?,
        environ: StringIterator?,
        term: String?,
        rows: Int,
        cols: Int,
    ): ShellSession = throw UnsupportedOperationException("platform shell not supported")
    override fun lookupUser(username: String?): PlatformUser =
        throw UnsupportedOperationException("user lookup not supported")
    override fun lookupSFTPServer(): String =
        throw UnsupportedOperationException("SFTP server not supported")
    override fun readSystemSSHHostKey(): String =
        throw UnsupportedOperationException("SSH host key not supported")
    override fun tailscaleHostname(): String = ""
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions?): BridgeSession =
        throw UnsupportedOperationException("platform bridge not supported")

    private fun InterfaceAddress.toPrefix(): String =
        if (address is Inet6Address) {
            "${Inet6Address.getByAddress(address.address).hostAddress}/$networkPrefixLength"
        } else {
            "${address.hostAddress}/$networkPrefixLength"
        }

    private fun LinkAddress.toPrefix(): String =
        if (address is Inet6Address) {
            "${Inet6Address.getByAddress(address.address).hostAddress}/$prefixLength"
        } else {
            "${address.hostAddress}/$prefixLength"
        }

    private class SimpleInterfaceIterator(
        private val it: Iterator<lantern.io.libbox.NetworkInterface>,
    ) : NetworkInterfaceIterator {
        override fun hasNext(): Boolean = it.hasNext()
        override fun next(): lantern.io.libbox.NetworkInterface = it.next()
    }

    private class SimpleStringIterator(
        private val it: Iterator<String>,
    ) : StringIterator {
        override fun len(): Int = 0
        override fun hasNext(): Boolean = it.hasNext()
        override fun next(): String = it.next()
    }
}

private object AimobixLocalResolver : LocalDNSTransport {

    private const val RCODE_NXDOMAIN = 3

    override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        val network = DefaultNetworkMonitor.defaultNetwork ?: error("No default network")
        runBlocking {
            suspendCoroutine { cont ->
                val resumed = AtomicBoolean(false)
                val signal = CancellationSignal()
                ctx.onCancel {
                    signal.cancel()
                    if (resumed.compareAndSet(false, true)) {
                        cont.resumeWithException(CancellationException())
                    }
                }
                DnsResolver.getInstance().rawQuery(
                    network,
                    message,
                    DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(),
                    signal,
                    object : DnsResolver.Callback<ByteArray> {
                        override fun onAnswer(answer: ByteArray, rcode: Int) {
                            if (rcode == 0) ctx.rawSuccess(answer) else ctx.errorCode(rcode)
                            if (resumed.compareAndSet(false, true)) cont.resume(Unit)
                        }

                        override fun onError(error: DnsResolver.DnsException) {
                            val cause = error.cause
                            if (cause is ErrnoException) {
                                ctx.errnoCode(cause.errno)
                                if (resumed.compareAndSet(false, true)) cont.resume(Unit)
                            } else if (resumed.compareAndSet(false, true)) {
                                cont.resumeWithException(error)
                            }
                        }
                    },
                )
            }
        }
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        val activeNetwork = DefaultNetworkMonitor.defaultNetwork ?: error("No default network")
        runBlocking {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                suspendCoroutine { cont ->
                    val resumed = AtomicBoolean(false)
                    val signal = CancellationSignal()
                    ctx.onCancel {
                        signal.cancel()
                        if (resumed.compareAndSet(false, true)) {
                            cont.resumeWithException(CancellationException())
                        }
                    }
                    val cb = object : DnsResolver.Callback<Collection<InetAddress>> {
                        override fun onAnswer(answer: Collection<InetAddress>, rcode: Int) {
                            if (rcode == 0) {
                                ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
                            } else {
                                ctx.errorCode(rcode)
                            }
                            if (resumed.compareAndSet(false, true)) cont.resume(Unit)
                        }

                        override fun onError(error: DnsResolver.DnsException) {
                            val cause = error.cause
                            if (cause is ErrnoException) {
                                ctx.errnoCode(cause.errno)
                                if (resumed.compareAndSet(false, true)) cont.resume(Unit)
                            } else if (resumed.compareAndSet(false, true)) {
                                cont.resumeWithException(error)
                            }
                        }
                    }
                    val type = when {
                        network.endsWith("4") -> DnsResolver.TYPE_A
                        network.endsWith("6") -> DnsResolver.TYPE_AAAA
                        else -> null
                    }
                    if (type != null) {
                        DnsResolver.getInstance().query(
                            activeNetwork,
                            domain,
                            type,
                            DnsResolver.FLAG_NO_RETRY,
                            Dispatchers.IO.asExecutor(),
                            signal,
                            cb,
                        )
                    } else {
                        DnsResolver.getInstance().query(
                            activeNetwork,
                            domain,
                            DnsResolver.FLAG_NO_RETRY,
                            Dispatchers.IO.asExecutor(),
                            signal,
                            cb,
                        )
                    }
                }
            } else {
                val answer = try {
                    activeNetwork.getAllByName(domain)
                } catch (_: UnknownHostException) {
                    ctx.errorCode(RCODE_NXDOMAIN)
                    return@runBlocking
                }
                ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
            }
        }
    }
}
