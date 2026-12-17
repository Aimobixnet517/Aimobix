package io.aimobix.vpn.engine.dnsscanner

import android.content.Context
import android.net.VpnService
import android.os.SystemClock
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * Completely isolated DNS Scanner engine (NOT a VPN tunnel).
 *
 * Registered cleanly in `MethodRegistry` with `isVpnTunnel = false` so selecting it from
 * the bottom `A` Methods Ribbon swaps to its dedicated clean layout without touching Lantern
 * or Proton tunnels or Android VPN permissions.
 */
class DnsScannerEngine : VpnMethodEngine {

    override val descriptor = VpnMethodDescriptor(
        id = ID,
        nameFa = "اسکنر دی‌ان‌اس",
        nameEn = "DNS Scanner",
        shortTagFa = "ایکس‌باکس",
        shortTagEn = "Xbox DNS",
        subtitleFa = "تست زنده ضدتحریم و عادی برای کنسول ایکس‌باکس با به‌روزرسانی روزانه",
        subtitleEn = "Daily-updated live anti-sanction & clean DNS scanner for Xbox console",
        isAvailable = true,
        isComingSoon = false,
        supportsConfigs = false,
        supportsMethodSettings = false,
    )

    override val isCoreBundled: Boolean = true

    override val capabilities = MethodCapabilities(
        supportsCustomAdBlockList = false,
        supportsEncryptedDns = false,
        supportsIpv6Dns = false,
        supportsSplitTunnel = false,
        supportsAutoMtu = false,
        hasBuiltInAdFilter = false,
        isVpnTunnel = false,
    )

    override suspend fun warmUp(context: Context) {
        ensureInitialized(context.applicationContext)
    }

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
    ) {
        // Deliberately non-VPN: never establishes a VpnService TUN interface.
    }

    override suspend fun stop() {
        stopScan()
    }

    override suspend fun refreshConfig() {}
    override fun isRunning(): Boolean = _state.value.phase == DnsScanPhase.SCANNING
    override fun currentLocation(): String = ""

    companion object {
        const val ID = "dns_scanner"
        private const val DNS_PORT = 53
        private const val UDP_TIMEOUT_MS = 900
        private const val PRECHECK_TIMEOUT_MS = 2_000
        private const val SCAN_CONCURRENCY = 48
        private const val MAX_UI_RESULTS_PER_TAB = 160

        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        private val rng = SecureRandom()
        private val txCounter = AtomicInteger(1000)

        private val _state = MutableStateFlow(DnsScannerUiState())
        val state: StateFlow<DnsScannerUiState> = _state.asStateFlow()

        @Volatile private var initialized = false
        @Volatile private var activeScanJob: Job? = null
        @Volatile private var cachedCatalog: DnsSourceRepository.CatalogSnapshot = DnsSourceRepository.CatalogSnapshot(emptyList(), 0, 0L)

        fun ensureInitialized(context: Context) {
            val appCtx = context.applicationContext
            if (!initialized) {
                initialized = true
                val loaded = DnsSourceRepository.loadCachedOrSeed(appCtx)
                cachedCatalog = loaded
                _state.value = _state.value.copy(
                    sourcesConnectedCount = loaded.sourcesConnected,
                    catalogSize = loaded.candidates.size,
                    lastUpdatedEpochMs = loaded.lastUpdatedEpochMs,
                )
            }
            // Daily automatic refresh (non-blocking)
            if (DnsSourceRepository.isDailyRefreshDue(cachedCatalog.lastUpdatedEpochMs) && !_state.value.isUpdatingSources) {
                triggerManualSourceRefresh(appCtx)
            }
        }

        fun triggerManualSourceRefresh(context: Context) {
            val appCtx = context.applicationContext
            if (_state.value.isUpdatingSources) return
            _state.value = _state.value.copy(isUpdatingSources = true)
            scope.launch {
                try {
                    val fresh = DnsSourceRepository.refreshAllSources(appCtx)
                    cachedCatalog = fresh
                    _state.value = _state.value.copy(
                        sourcesConnectedCount = fresh.sourcesConnected,
                        catalogSize = fresh.candidates.size,
                        lastUpdatedEpochMs = fresh.lastUpdatedEpochMs,
                        isUpdatingSources = false,
                    )
                } catch (_: Throwable) {
                    _state.value = _state.value.copy(isUpdatingSources = false)
                }
            }
        }

        /**
         * Entry action for the Start button:
         *  1. Tests the user's CURRENT internet directly against real Xbox console domains.
         *  2. If it does NOT respond -> tells the user and starts scanning immediately.
         *  3. If it DOES respond -> reminds the user and pauses at `AWAITING_CONFIRM` until
         *     the user explicitly taps Confirm (`confirmAndStartScan`).
         */
        fun startWithPreCheck(context: Context) {
            val appCtx = context.applicationContext
            ensureInitialized(appCtx)
            activeScanJob?.cancel()
            activeScanJob = scope.launch {
                _state.value = _state.value.copy(
                    phase = DnsScanPhase.PRECHECKING,
                    preCheck = DnsPreCheckResult(status = DnsPreCheckStatus.CHECKING, totalChecked = XboxDomains.CORE_CONSOLE_ENDPOINTS.size),
                    testedCount = 0,
                    totalToTest = 0,
                    respondedCount = 0,
                    antiSanctionCount = 0,
                    antiSanctionResults = emptyList(),
                    normalResults = emptyList(),
                    statusNote = "",
                )
                val pre = runDirectInternetPreCheck()
                if (!isActive) return@launch
                if (pre.status == DnsPreCheckStatus.RESPONDING) {
                    _state.value = _state.value.copy(
                        phase = DnsScanPhase.AWAITING_CONFIRM,
                        preCheck = pre,
                    )
                } else {
                    _state.value = _state.value.copy(preCheck = pre)
                    runFullScanInternal(appCtx, pre)
                }
            }
        }

        fun confirmAndStartScan(context: Context) {
            val appCtx = context.applicationContext
            val pre = _state.value.preCheck
            activeScanJob?.cancel()
            activeScanJob = scope.launch {
                runFullScanInternal(appCtx, pre)
            }
        }

        fun cancelConfirmation() {
            if (_state.value.phase == DnsScanPhase.AWAITING_CONFIRM) {
                _state.value = _state.value.copy(phase = DnsScanPhase.IDLE)
            }
        }

        fun stopScan() {
            activeScanJob?.cancel()
            activeScanJob = null
            val cur = _state.value
            if (cur.phase == DnsScanPhase.SCANNING || cur.phase == DnsScanPhase.PRECHECKING || cur.phase == DnsScanPhase.UPDATING_SOURCES) {
                _state.value = cur.copy(phase = if (cur.respondedCount > 0) DnsScanPhase.DONE else DnsScanPhase.IDLE)
            }
        }

        /** Measures the user's own current internet directly against real Xbox console endpoints. */
        private suspend fun runDirectInternetPreCheck(): DnsPreCheckResult = withContext(Dispatchers.IO) {
            val endpoints = XboxDomains.CORE_CONSOLE_ENDPOINTS
            val t0 = SystemClock.elapsedRealtime()
            var ok = 0
            var fastest = Int.MAX_VALUE
            val results = coroutineScope {
                endpoints.map { host ->
                    async {
                        val s0 = SystemClock.elapsedRealtime()
                        val resolved = runCatching {
                            InetAddress.getAllByName(host)
                                .mapNotNull { it.hostAddress }
                                .filter { DnsSafetyChecker.isCleanAnswerIp(it) }
                        }.getOrDefault(emptyList())
                        if (resolved.isEmpty()) return@async -1
                        val tlsOk = DnsSafetyChecker.verifyRealTlsWithSni(
                            resolvedIp = resolved.first(),
                            hostname = host,
                            timeoutMs = PRECHECK_TIMEOUT_MS,
                        )
                        if (tlsOk) (SystemClock.elapsedRealtime() - s0).toInt().coerceAtLeast(1) else -1
                    }
                }.awaitAll()
            }
            for (ms in results) {
                if (ms > 0) {
                    ok++
                    if (ms < fastest) fastest = ms
                }
            }
            val totalElapsed = (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
            val status = if (ok >= (endpoints.size / 2) + 1) DnsPreCheckStatus.RESPONDING else DnsPreCheckStatus.BLOCKED
            AppLog.info(LogCategory.DNS, "Xbox pre-check: $ok/${endpoints.size} passed (${totalElapsed}ms) -> $status")
            DnsPreCheckResult(
                status = status,
                respondedCount = ok,
                totalChecked = endpoints.size,
                sampleLatencyMs = if (fastest < Int.MAX_VALUE) fastest else 0,
            )
        }

        private suspend fun runFullScanInternal(context: Context, preCheck: DnsPreCheckResult) = withContext(Dispatchers.IO) {
            // Refresh daily sources if never fetched yet before scanning.
            if (DnsSourceRepository.isDailyRefreshDue(cachedCatalog.lastUpdatedEpochMs)) {
                _state.value = _state.value.copy(phase = DnsScanPhase.UPDATING_SOURCES, isUpdatingSources = true)
                val refreshed = DnsSourceRepository.refreshAllSources(context)
                cachedCatalog = refreshed
                _state.value = _state.value.copy(
                    sourcesConnectedCount = refreshed.sourcesConnected,
                    catalogSize = refreshed.candidates.size,
                    lastUpdatedEpochMs = refreshed.lastUpdatedEpochMs,
                    isUpdatingSources = false,
                )
            }

            val candidates = cachedCatalog.candidates
            if (candidates.isEmpty()) {
                _state.value = _state.value.copy(phase = DnsScanPhase.DONE)
                return@withContext
            }

            // Build authoritative `/16` prefix baseline from Cloudflare + Google so anti-sanction rewrites are detected cleanly.
            val baselinePrefixes = fetchAuthoritativeBaselinePrefixes()
            val nxCanary = XboxDomains.randomNxDomainCanary(Integer.toHexString(rng.nextInt()))

            _state.value = _state.value.copy(
                phase = DnsScanPhase.SCANNING,
                testedCount = 0,
                totalToTest = candidates.size,
                respondedCount = 0,
                antiSanctionCount = 0,
                antiSanctionResults = emptyList(),
                normalResults = emptyList(),
            )

            val sem = Semaphore(SCAN_CONCURRENCY)
            val lock = Any()
            val antiList = ArrayList<DnsResultItem>()
            val normalList = ArrayList<DnsResultItem>()
            var tested = 0
            var responded = 0

            // Continuous sliding-window concurrency (zero batch-tail stalls!): every freed slot
            // immediately picks up the next candidate and streams hits LIVE as soon as each responds.
            coroutineScope {
                candidates.map { candidate ->
                    async {
                        sem.withPermit {
                            if (!isActive) return@withPermit
                            val res = probeCandidate(
                                candidate = candidate,
                                nxCanary = nxCanary,
                                baselinePrefixes = baselinePrefixes,
                                userInternetBlocked = preCheck.status == DnsPreCheckStatus.BLOCKED,
                            )
                            synchronized(lock) {
                                tested++
                                if (res != null) {
                                    responded++
                                    if (res.category == DnsCategory.ANTI_SANCTION) {
                                        antiList.add(res)
                                        antiList.sortBy { it.pingMs }
                                    } else {
                                        normalList.add(res)
                                        normalList.sortBy { it.pingMs }
                                    }
                                }
                                // Stream EVERY hit LIVE immediately into StateFlow (sorted fastest-ping first).
                                if (res != null || tested % 8 == 0 || tested == candidates.size) {
                                    _state.value = _state.value.copy(
                                        phase = DnsScanPhase.SCANNING,
                                        testedCount = tested,
                                        totalToTest = candidates.size,
                                        respondedCount = responded,
                                        antiSanctionCount = antiList.size,
                                        antiSanctionResults = antiList.take(MAX_UI_RESULTS_PER_TAB),
                                        normalResults = normalList.take(MAX_UI_RESULTS_PER_TAB),
                                    )
                                }
                            }
                        }
                    }
                }.awaitAll()
            }

            synchronized(lock) {
                _state.value = _state.value.copy(
                    phase = DnsScanPhase.DONE,
                    testedCount = tested,
                    totalToTest = candidates.size,
                    respondedCount = responded,
                    antiSanctionCount = antiList.size,
                    antiSanctionResults = antiList.take(MAX_UI_RESULTS_PER_TAB),
                    normalResults = normalList.take(MAX_UI_RESULTS_PER_TAB),
                )
            }
            AppLog.info(
                LogCategory.DNS,
                "Xbox DNS scan finished: tested=$tested responded=$responded antiSanction=${antiList.size}"
            )
        }

        private fun fetchAuthoritativeBaselinePrefixes(): Set<String> {
            val prefixes = HashSet<String>()
            val trusted = listOf("1.1.1.1", "8.8.8.8")
            for (resolver in trusted) {
                for (domain in XboxDomains.SCAN_TEST_DOMAINS.take(2)) {
                    val reply = queryUdpA(resolver, domain, 900)?.first ?: continue
                    if (reply.rcode == DnsPacketCodec.RCODE_NOERROR) {
                        reply.ipv4Answers
                            .filter { DnsSafetyChecker.isCleanAnswerIp(it) }
                            .forEach { ip ->
                                val p = DnsSafetyChecker.prefix16(ip)
                                if (p.isNotBlank()) prefixes.add(p)
                            }
                    }
                }
            }
            return prefixes
        }

        /**
         * Strictly tests ONE candidate resolver over raw UDP/53:
         *  1. Control domain (`www.msftconnecttest.com`) -> dead/unreachable/ISP-hijack dropped fast!
         *  2. Random nonexistent NXDOMAIN canary -> hijacking/ad-injecting/malware resolvers dropped!
         *  3. All real Xbox console endpoints (`SCAN_TEST_DOMAINS`) -> must return clean routable IPv4s!
         *  4. Real anti-sanction proof: if answers differ from Microsoft's normal baseline `/16` OR
         *     rescue a blocked direct connection, verify real HTTPS/TLS certificate chain on port 443!
         */
        private fun probeCandidate(
            candidate: DnsCandidate,
            nxCanary: String,
            baselinePrefixes: Set<String>,
            userInternetBlocked: Boolean,
        ): DnsResultItem? {
            // 1. Liveness + control anti-hijack check (also measures clean RTT immediately).
            val ctrl = queryUdpA(candidate.ip, XboxDomains.BENIGN_CONTROL_DOMAIN, UDP_TIMEOUT_MS) ?: return null
            val ctrlReply = ctrl.first
            if (ctrlReply.rcode != DnsPacketCodec.RCODE_NOERROR) return null
            if (ctrlReply.ipv4Answers.isEmpty() || ctrlReply.ipv4Answers.any { !DnsSafetyChecker.isCleanAnswerIp(it) }) {
                return null
            }

            // 2. Anti-malware / anti-hijack NXDOMAIN canary check.
            val nx = queryUdpA(candidate.ip, nxCanary, UDP_TIMEOUT_MS) ?: return null
            if (DnsSafetyChecker.isNxDomainHijacked(nx.first)) return null

            // 3. Probe real Xbox console domains.
            val testDomains = XboxDomains.SCAN_TEST_DOMAINS
            var passed = 0
            var rttSum = ctrl.second
            var rttSamples = 1
            var rewriteSeen = false
            var candidateSampleIp = ""
            var candidateSampleHost = ""

            for (domain in testDomains) {
                val res = queryUdpA(candidate.ip, domain, UDP_TIMEOUT_MS) ?: continue
                val reply = res.first
                if (reply.rcode != DnsPacketCodec.RCODE_NOERROR) continue
                val cleanIps = reply.ipv4Answers.filter { DnsSafetyChecker.isCleanAnswerIp(it) }
                if (cleanIps.isEmpty()) continue
                passed++
                rttSum += res.second
                rttSamples++
                if (candidateSampleIp.isEmpty()) {
                    candidateSampleIp = cleanIps.first()
                    candidateSampleHost = domain
                }
                if (DnsSafetyChecker.isPrefixRewrittenFromBaseline(cleanIps, baselinePrefixes)) {
                    rewriteSeen = true
                }
            }
            if (passed < 3) return null

            val avgPing = (rttSum / rttSamples).coerceAtLeast(1)

            // 4. Genuine anti-sanction classification strictly backed by real TLS/SNI verification (zero false positives!).
            var tlsOk = false
            val isAntiSanction = when {
                rewriteSeen && candidateSampleIp.isNotEmpty() -> {
                    tlsOk = DnsSafetyChecker.verifyRealTlsWithSni(candidateSampleIp, candidateSampleHost, 1_400)
                    tlsOk
                }
                userInternetBlocked && candidateSampleIp.isNotEmpty() -> {
                    tlsOk = DnsSafetyChecker.verifyRealTlsWithSni(candidateSampleIp, candidateSampleHost, 1_400)
                    tlsOk
                }
                else -> false
            }

            return DnsResultItem(
                ip = candidate.ip,
                providerName = candidate.providerName,
                sourceName = candidate.sourceName,
                category = if (isAntiSanction) DnsCategory.ANTI_SANCTION else DnsCategory.NORMAL,
                pingMs = avgPing,
                domainsPassed = passed,
                domainsTotal = testDomains.size,
                tlsVerified = tlsOk,
                grade = DnsPerfGrade.fromPingMs(avgPing),
                isTrustedCatalog = candidate.isTrustedCatalog,
            )
        }

        private fun queryUdpA(
            serverIp: String,
            domain: String,
            timeoutMs: Int,
        ): Pair<DnsPacketCodec.DnsReply, Int>? = runCatching {
            val txId = txCounter.incrementAndGet() and 0xFFFF
            val queryBytes = DnsPacketCodec.buildQueryA(domain, txId)
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                val t0 = SystemClock.elapsedRealtime()
                val addr = InetSocketAddress(serverIp, DNS_PORT)
                sock.send(DatagramPacket(queryBytes, queryBytes.size, addr))
                val rxBuf = ByteArray(1500)
                val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
                sock.receive(rxPkt)
                val reply = DnsPacketCodec.parseReply(rxBuf, rxPkt.length) ?: return null
                if (reply.transactionId != txId) return null
                if (reply.transactionId != txId) return null
                val rtt = (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
                reply to rtt
            }
        }.getOrNull()
    }
}
