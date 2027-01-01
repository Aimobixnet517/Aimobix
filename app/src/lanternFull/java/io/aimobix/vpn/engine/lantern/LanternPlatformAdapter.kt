package io.aimobix.vpn.engine.lantern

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
import android.util.Log
import androidx.annotation.RequiresApi
import io.aimobix.vpn.model.AppRoutingMode
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.GlobalDnsResolver
import io.aimobix.vpn.engine.core.SpeedConfigProfile

/**
 * Clean Aimobix implementation of Lantern's `utils.PlatformInterface` bound directly to
 * Android's `VpnService`. Integrates:
 *  - Truly automatic MTU derived from physical link MTU, carrier type & IPv6 headroom.
 *  - Split Tunnel app routing (`ALL_APPS` vs `EXCLUDE_SELECTED` with user-picked packages).
 *  - Global DNS (`Auto` / `DoT` / `DoH` / `IPv4` / `IPv6` / Custom) + AdBlock NXDOMAIN enforcement.
 *  - Defensive JNI exception handling so OEM/Android edge cases never SIGABRT the Go runtime.
 */
internal class LanternPlatformAdapter(
    private val vpnService: VpnService,
    private val createBuilder: () -> VpnService.Builder,
    private val socketGuard: SocketGuard,
    private val getPolicy: () -> GlobalVpnPolicy,
    private val onRestartRequested: () -> Unit,
    private val onClosedByCore: () -> Unit,
) : PlatformInterface {

    private val connectivity: ConnectivityManager? =
        runCatching { vpnService.getSystemService(ConnectivityManager::class.java) }.getOrNull()

    @Volatile
    private var tunFd: ParcelFileDescriptor? = null

    private val loggedSocketFailure = AtomicBoolean(false)

    @Synchronized
    fun closeTun() {
        runCatching { tunFd?.close() }
        tunFd = null
    }

    override fun localDNSTransport(): LocalDNSTransport = AimobixLocalResolver

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun useProcFS(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    override fun autoDetectInterfaceControl(fd: Int) {
        runCatching {
            socketGuard.protectOrBind(
                fd = fd,
                protectFd = { target -> vpnService.protect(target) },
                physicalNetwork = { DefaultNetworkMonitor.physicalNetwork() },
            )
        }.onFailure { t ->
            Log.w(TAG, "autoDetectInterfaceControl($fd) failed", t)
            if (loggedSocketFailure.compareAndSet(false, true)) {
                ConnectTrace.record("protect/bind($fd) failed: ${t::class.java.simpleName}: ${t.message}")
            }
        }
    }

    override fun openTun(tunOptions: TunOptions): Int {
        val policy = getPolicy()
        val linkProfile = DefaultNetworkMonitor.inspectPhysicalLink(vpnService)
        val rawMtu = tunOptions.mtu
        val mtu = SpeedConfigProfile.resolveAutoMtu(
            requestedMtu = rawMtu,
            physicalLinkMtu = linkProfile.mtu,
            isCellular = linkProfile.isCellular,
            hasIpv6 = linkProfile.hasGlobalIpv6,
        )
        VpnStateBus.updateAutoMtu(mtu)
        AppLog.info(
            LogCategory.MTU,
            "Auto MTU=$mtu (req=$rawMtu linkMtu=${linkProfile.mtu} cellular=${linkProfile.isCellular} v6=${linkProfile.hasGlobalIpv6} if=${linkProfile.interfaceName})"
        )

        val builder = createBuilder()
            .setSession("Aimobix")
            .setMtu(mtu)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { builder.setMetered(false) }
        }

        val v4Addrs = mutableListOf<Pair<String, Int>>()
        val v4 = tunOptions.inet4Address
        while (v4.hasNext()) {
            val addr = v4.next()
            v4Addrs.add(addr.address() to addr.prefix())
            builder.addAddress(addr.address(), addr.prefix())
        }

        val v6Addrs = mutableListOf<Pair<String, Int>>()
        val v6 = tunOptions.inet6Address
        while (v6.hasNext()) {
            val addr = v6.next()
            v6Addrs.add(addr.address() to addr.prefix())
            builder.addAddress(addr.address(), addr.prefix())
        }

        val dnsServers = mutableListOf<String>()
        var r4Count = 0
        var r6Count = 0
        var e4Count = 0
        var e6Count = 0
        if (tunOptions.autoRoute) {
            if (tunOptions.dnsMode.value != Libbox.DNSModeDisabled) {
                val (activeDnsMode, activeDnsEndpoints) = DnsConfigHelper.activeEndpoints(policy.dnsConfig)
                val rawDns = mutableListOf<String>()
                val dns = tunOptions.dnsServerAddress
                while (dns.hasNext()) {
                    rawDns.add(dns.next())
                }
                val finalDns = if ((activeDnsMode == DnsMode.IPV4 || activeDnsMode == DnsMode.IPV6) && activeDnsEndpoints.isNotEmpty()) {
                    activeDnsEndpoints
                } else {
                    SpeedConfigProfile.sanitizeDnsServers(rawDns)
                }
                dnsServers.addAll(finalDns)
                for (server in finalDns) {
                    builder.addDnsServer(server)
                }
                AppLog.info(
                    LogCategory.DNS,
                    "TUN DNS configured: mode=${activeDnsMode.name} tunDns=${finalDns.joinToString(",")} resolver=${DnsConfigHelper.summaryLabel(policy.dnsConfig)}"
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val r4 = tunOptions.inet4RouteAddress
                while (r4.hasNext()) {
                    val p = r4.next()
                    builder.addRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                    r4Count++
                }
                if (r4Count == 0 && v4Addrs.isNotEmpty()) {
                    builder.addRoute("0.0.0.0", 0)
                    r4Count = 1
                }

                val r6 = tunOptions.inet6RouteAddress
                while (r6.hasNext()) {
                    val p = r6.next()
                    builder.addRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                    r6Count++
                }
                if (r6Count == 0) {
                    if (v6Addrs.isEmpty()) {
                        builder.addAddress("fdfe:dcba:9876::1", 126)
                        v6Addrs.add("fdfe:dcba:9876::1" to 126)
                    }
                    builder.addRoute(IpPrefix(InetAddress.getByName("::"), 0))
                    r6Count = 1
                }

                val e4 = tunOptions.inet4RouteExcludeAddress
                while (e4.hasNext()) {
                    val p = e4.next()
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                    e4Count++
                }
                val e6 = tunOptions.inet6RouteExcludeAddress
                while (e6.hasNext()) {
                    val p = e6.next()
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                    e6Count++
                }
            } else {
                val r4 = tunOptions.inet4RouteRange
                while (r4.hasNext()) {
                    val p = r4.next()
                    io.aimobix.vpn.engine.core.IranRoutes.add(vpnService, builder, p.address(), p.prefix(), policy.smartRouting)
                    r4Count++
                }
                val r6 = tunOptions.inet6RouteRange
                while (r6.hasNext()) {
                    val p = r6.next()
                    io.aimobix.vpn.engine.core.IranRoutes.add(vpnService, builder, p.address(), p.prefix(), policy.smartRouting)
                    r6Count++
                }
                if (r4Count == 0 && v4Addrs.isNotEmpty()) {
                    builder.addRoute("0.0.0.0", 0)
                    r4Count = 1
                }
                if (r6Count == 0) {
                    if (v6Addrs.isEmpty()) {
                        builder.addAddress("fdfe:dcba:9876::1", 126)
                        v6Addrs.add("fdfe:dcba:9876::1" to 126)
                    }
                    builder.addRoute("::", 0)
                    r6Count = 1
                }
            }
        }

        // Split Tunnel App Routing
        io.aimobix.vpn.engine.core.IranRoutes.exclude(vpnService, builder, policy.smartRouting)
        var excludedApps = 0
        val targets = policy.effectiveExcludedPackages(vpnService.packageName)
        for (pkg in targets) {
            // A failed exclusion silently routes the user's excluded app through the VPN.
            // Abort with a visible TUN setup error instead of claiming the requested policy applied.
            builder.addDisallowedApplication(pkg)
            excludedApps++
        }
        ConnectTrace.record(
            "openTun(mtu=$mtu v4=${v4Addrs.size} v6=${v6Addrs.size} " +
                "dns=${dnsServers.joinToString(",")} r4=$r4Count r6=$r6Count v6sink=${v6Addrs.any { it.first.startsWith("fdfe:") }} " +
                "smart=${policy.smartRouting} appMode=${policy.appRoutingMode.key} excluded=$excludedApps ads=${policy.blockAds})"
        )

        val pfd = try {
            socketGuard.establishWithProtectedSockets(
                protectFd = { fd -> vpnService.protect(fd) },
                establish = {
                    closeTun()
                    builder.establish()
                        ?: error("VPN permission revoked (close any other active VPN app and tap A again)")
                },
            )
        } catch (t: Throwable) {
            ConnectTrace.record("openTun establish FAILED: ${t::class.java.simpleName}: ${t.message}")
            throw t
        }
        tunFd = pfd
        ConnectTrace.record("openTun established fd=${pfd.fd}")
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
        val cm = connectivity ?: error("ConnectivityManager unavailable")
        val uid = cm.getConnectionOwnerUid(
            ipProtocol,
            InetSocketAddress(sourceAddress, sourcePort),
            InetSocketAddress(destinationAddress, destinationPort),
        )
        if (uid == Process.INVALID_UID) error("Connection owner not found")
        val pkgs = runCatching { vpnService.packageManager.getPackagesForUid(uid)?.toList() }
            .getOrNull()
            .orEmpty()
        return ConnectionOwner().apply {
            userId = uid
            userName = pkgs.firstOrNull().orEmpty()
            setAndroidPackageNames(SimpleStringIterator(pkgs.iterator()))
        }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        runCatching { DefaultNetworkMonitor.startInterfaceMonitor(listener) }
            .onFailure { t -> Log.w(TAG, "startDefaultInterfaceMonitor failed", t) }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        runCatching { DefaultNetworkMonitor.stopInterfaceMonitor() }
    }

    override fun getInterfaces(): NetworkInterfaceIterator =
        collectNetworkInterfaces(connectivity)

    override fun underNetworkExtension(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun clearDNSCache() {
        GlobalDnsResolver.clearCache()
    }
    override fun readWIFIState(): WIFIState? = null
    override fun registerMyInterface(name: String?) {}
    override fun sendNotification(notification: Notification?) {}
    override fun cancelNotification(identifier: String?, typeID: Int) {}
    override fun restartService() {
        onRestartRequested()
    }
    override fun postServiceClose() {
        closeTun()
        runCatching { onClosedByCore() }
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

    companion object {
        private const val TAG = "LanternPlatformAdapter"
    }
}

internal fun collectNetworkInterfaces(connectivity: ConnectivityManager?): NetworkInterfaceIterator {
    val cm = connectivity ?: return SimpleInterfaceIterator(emptyList<lantern.io.libbox.NetworkInterface>().iterator())
    val networks = runCatching { cm.allNetworks }.getOrDefault(emptyArray())
    val netInterfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
        .getOrDefault(emptyList())
    val out = mutableListOf<lantern.io.libbox.NetworkInterface>()

    for (network in networks) {
        runCatching {
            val lp = cm.getLinkProperties(network) ?: return@runCatching
            val caps = cm.getNetworkCapabilities(network) ?: return@runCatching
            val name = lp.interfaceName ?: return@runCatching
            val ni = netInterfaces.firstOrNull { it.name == name }

            val box = lantern.io.libbox.NetworkInterface()
            box.name = name
            box.index = ni?.index ?: Os.if_nametoindex(name)
            box.mtu = ni?.mtu ?: lp.mtu.takeIf { it > 0 } ?: SpeedConfigProfile.OPTIMAL_LOCAL_MTU
            box.dnsServer = SimpleStringIterator(lp.dnsServers.mapNotNull { it.hostAddress }.iterator())
            box.gateway = SimpleStringIterator(
                lp.routes
                    .filter { it.destination.prefixLength == 0 }
                    .mapNotNull { it.gateway }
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
            if (ni != null) {
                if (ni.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
                if (ni.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
                if (runCatching { ni.supportsMulticast() }.getOrDefault(false)) {
                    flags = flags or OsConstants.IFF_MULTICAST
                }
            } else {
                flags = flags or OsConstants.IFF_MULTICAST
            }
            box.flags = flags
            box.metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            out.add(box)
        }.onFailure { t ->
            Log.w("LanternPlatformAdapter", "Skipping interface entry", t)
        }
    }
    return SimpleInterfaceIterator(out.iterator())
}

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

internal object AimobixLocalResolver : LocalDNSTransport {

    private const val RCODE_SERVFAIL = 2
    private const val RCODE_NXDOMAIN = 3

    override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        val domain = DnsConfigHelper.extractQueryDomain(message)
        if (domain != null && GlobalDnsResolver.checkAdBlock(domain)) {
            val blockedReply = DnsConfigHelper.buildSyntheticResponse(message, DnsConfigHelper.RCODE_NXDOMAIN)
            runCatching { ctx.rawSuccess(blockedReply) }
            return
        }

        val network = DefaultNetworkMonitor.physicalNetwork()
        if (network == null) {
            runCatching { ctx.errorCode(RCODE_SERVFAIL) }
            return
        }
        // Use user's chosen global DNS (DoT/DoH/IPv4/IPv6/Custom) when non-Auto.
        val customReply = runCatching { GlobalDnsResolver.exchangeIfCustom(message, network) }.getOrNull()
        if (customReply != null) {
            val (rcode, _) = DnsConfigHelper.parseResponseAddresses(customReply)
            runCatching {
                if (rcode == 0) ctx.rawSuccess(customReply) else ctx.errorCode(rcode)
            }
            return
        }

        // An explicitly selected resolver must never silently fall back to the
        // physical system DNS when it fails or its configuration is invalid.
        if (GlobalDnsResolver.currentConfig().mode != DnsMode.AUTO) {
            runCatching { ctx.errorCode(RCODE_SERVFAIL) }
            return
        }
        try {
            runBlocking {
                val signal = CancellationSignal()
                val done = withTimeoutOrNull(SpeedConfigProfile.DNS_QUERY_TIMEOUT_MS) {
                    suspendCoroutine { cont ->
                        val resumed = AtomicBoolean(false)
                        ctx.onCancel {
                            signal.cancel()
                            if (resumed.compareAndSet(false, true)) {
                                cont.resumeWithException(CancellationException())
                            }
                        }
                        DnsResolver.getInstance().rawQuery(
                            network,
                            message,
                            DnsResolver.FLAG_EMPTY,
                            Dispatchers.IO.asExecutor(),
                            signal,
                            object : DnsResolver.Callback<ByteArray> {
                                override fun onAnswer(answer: ByteArray, rcode: Int) {
                                    runCatching {
                                        if (rcode == 0) ctx.rawSuccess(answer) else ctx.errorCode(rcode)
                                    }
                                    if (resumed.compareAndSet(false, true)) cont.resume(Unit)
                                }

                                override fun onError(error: DnsResolver.DnsException) {
                                    val cause = error.cause
                                    runCatching {
                                        if (cause is ErrnoException) {
                                            ctx.errnoCode(cause.errno)
                                        } else {
                                            ctx.errorCode(RCODE_SERVFAIL)
                                        }
                                    }
                                    if (resumed.compareAndSet(false, true)) cont.resume(Unit)
                                }
                            },
                        )
                    }
                    true
                }
                if (done == null) {
                    runCatching { signal.cancel() }
                    runCatching { ctx.errorCode(RCODE_SERVFAIL) }
                }
            }
        } catch (_: CancellationException) {
            // Cancelled cleanly by Go core.
        } catch (_: Throwable) {
            runCatching { ctx.errorCode(RCODE_SERVFAIL) }
        }
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        if (GlobalDnsResolver.checkAdBlock(domain)) {
            runCatching { ctx.errorCode(RCODE_NXDOMAIN) }
            return
        }

        val activeNetwork = DefaultNetworkMonitor.physicalNetwork()
        if (activeNetwork == null) {
            runCatching { ctx.errorCode(RCODE_SERVFAIL) }
            return
        }
        val qtype = if (network.endsWith("6")) DnsConfigHelper.QTYPE_AAAA else DnsConfigHelper.QTYPE_A
        val query = DnsConfigHelper.buildQueryPacket(domain, qtype)
        val customReply = runCatching { GlobalDnsResolver.exchangeIfCustom(query, activeNetwork) }.getOrNull()
        if (customReply != null) {
            val (rcode, ips) = DnsConfigHelper.parseResponseAddresses(customReply)
            runCatching {
                if (rcode == 0 && ips.isNotEmpty()) {
                    ctx.success(ips.joinToString("\n"))
                } else {
                    ctx.errorCode(if (rcode != 0) rcode else RCODE_NXDOMAIN)
                }
            }
            return
        }

        if (GlobalDnsResolver.currentConfig().mode != DnsMode.AUTO) {
            runCatching { ctx.errorCode(RCODE_SERVFAIL) }
            return
        }
        try {
            runBlocking {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val signal = CancellationSignal()
                    val done = withTimeoutOrNull(SpeedConfigProfile.DNS_QUERY_TIMEOUT_MS) {
                        suspendCoroutine { cont ->
                            val resumed = AtomicBoolean(false)
                            ctx.onCancel {
                                signal.cancel()
                                if (resumed.compareAndSet(false, true)) {
                                    cont.resumeWithException(CancellationException())
                                }
                            }
                            val cb = object : DnsResolver.Callback<Collection<InetAddress>> {
                                override fun onAnswer(answer: Collection<InetAddress>, rcode: Int) {
                                    runCatching {
                                        if (rcode == 0) {
                                            ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
                                        } else {
                                            ctx.errorCode(rcode)
                                        }
                                    }
                                    if (resumed.compareAndSet(false, true)) cont.resume(Unit)
                                }

                                override fun onError(error: DnsResolver.DnsException) {
                                    val cause = error.cause
                                    runCatching {
                                        if (cause is ErrnoException) {
                                            ctx.errnoCode(cause.errno)
                                        } else {
                                            ctx.errorCode(RCODE_SERVFAIL)
                                        }
                                    }
                                    if (resumed.compareAndSet(false, true)) cont.resume(Unit)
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
                                    DnsResolver.FLAG_EMPTY,
                                    Dispatchers.IO.asExecutor(),
                                    signal,
                                    cb,
                                )
                            } else {
                                DnsResolver.getInstance().query(
                                    activeNetwork,
                                    domain,
                                    DnsResolver.FLAG_EMPTY,
                                    Dispatchers.IO.asExecutor(),
                                    signal,
                                    cb,
                                )
                            }
                        }
                        true
                    }
                    if (done == null) {
                        runCatching { signal.cancel() }
                        runCatching { ctx.errorCode(RCODE_SERVFAIL) }
                    }
                } else {
                    val answer = try {
                        activeNetwork.getAllByName(domain)
                    } catch (_: UnknownHostException) {
                        runCatching { ctx.errorCode(RCODE_NXDOMAIN) }
                        return@runBlocking
                    }
                    runCatching { ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n")) }
                }
            }
        } catch (_: CancellationException) {
            // Cancelled cleanly by Go core.
        } catch (_: Throwable) {
            runCatching { ctx.errorCode(RCODE_SERVFAIL) }
        }
    }
}
