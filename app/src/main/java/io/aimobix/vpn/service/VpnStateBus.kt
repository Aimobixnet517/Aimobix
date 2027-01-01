package io.aimobix.vpn.service

import io.aimobix.vpn.BuildConfig
import io.aimobix.vpn.engine.lantern.LanternServers
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnRuntimeState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide reactive VPN state shared by AimobixVpnService, Quick Settings tile, and Compose UI.
 */
object VpnStateBus {

    private val _state = MutableStateFlow(
        VpnRuntimeState(coreBundled = BuildConfig.LANTERN_CORE_BUNDLED)
    )
    val state: StateFlow<VpnRuntimeState> = _state.asStateFlow()

    /** Monotonic counter incremented on Connected/Disconnected so the IP readout refreshes immediately. */
    private val _ipRefreshSignal = MutableStateFlow(0L)
    val ipRefreshSignal: StateFlow<Long> = _ipRefreshSignal.asStateFlow()

    /**
     * Live, human-readable feed of config-test outcomes (who passed, who failed and
     * how fast). Engines append one entry per probe so the UI can show results as
     * they land instead of a single summary at the end of a 277-profile sweep.
     */
    private val _testLog = MutableStateFlow<List<String>>(emptyList())
    val testLog: StateFlow<List<String>> = _testLog.asStateFlow()
    private val testLogLock = Any()
    private val testLogBuffer = ArrayDeque<String>()

    /** Appends one test event (max [MAX_TEST_EVENTS] kept, oldest dropped). */
    fun recordTestEvent(message: String) {
        synchronized(testLogLock) {
            testLogBuffer.addLast(message)
            while (testLogBuffer.size > MAX_TEST_EVENTS) testLogBuffer.removeFirst()
            _testLog.value = testLogBuffer.toList()
        }
    }

    /** Clears the live test feed — call at the start of a fresh batch/sweep. */
    fun clearTestEvents() {
        synchronized(testLogLock) {
            testLogBuffer.clear()
            _testLog.value = emptyList()
        }
    }

    private const val MAX_TEST_EVENTS = 120

    /** Live server/config list for whichever active method exposes selectable configs (e.g. Lantern). */
    private val _serverConfigs = MutableStateFlow<List<ServerConfigItem>>(emptyList())
    val serverConfigs: StateFlow<List<ServerConfigItem>> = _serverConfigs.asStateFlow()
    private val legacySnapshotLock = Any()
    @Volatile private var legacySnapshotMethodId: String? = null

    /** Per-method snapshots — the UI reads ONLY the entry of the selected method. */
    private val _configsByMethod = MutableStateFlow<Map<String, List<ServerConfigItem>>>(emptyMap())
    val serverConfigsByMethod: StateFlow<Map<String, List<ServerConfigItem>>> = _configsByMethod.asStateFlow()

    // Testing/selection state is scoped to an engine just like the config list. Without this,
    // a test in one engine can make another engine's rows spin (or select a same-named server).
    private val _isTestingConfigs = MutableStateFlow(false)
    val isTestingConfigs: StateFlow<Boolean> = _isTestingConfigs.asStateFlow()
    private val _testingConfigsByMethod = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val testingConfigsByMethod: StateFlow<Map<String, Boolean>> = _testingConfigsByMethod.asStateFlow()

    private val _selectedConfigTag = MutableStateFlow(LanternServers.AUTO_TAG)
    val selectedConfigTag: StateFlow<String> = _selectedConfigTag.asStateFlow()
    private val _selectedConfigTagsByMethod = MutableStateFlow<Map<String, String>>(emptyMap())
    val selectedConfigTagsByMethod: StateFlow<Map<String, String>> = _selectedConfigTagsByMethod.asStateFlow()

    /** Tags currently being latency-tested individually so rows show per-item spinners. */
    private val _testingServerTags = MutableStateFlow<Set<String>>(emptySet())
    val testingServerTags: StateFlow<Set<String>> = _testingServerTags.asStateFlow()
    private val _testingServerTagsByMethod = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val testingServerTagsByMethod: StateFlow<Map<String, Set<String>>> = _testingServerTagsByMethod.asStateFlow()

    @Volatile
    var lastConnectAttemptMs: Long = 0L
        private set

    fun setConnecting(methodId: String, detail: String = "") {
        val wasConnecting = _state.value.phase == ConnectionPhase.CONNECTING
        if (!wasConnecting) {
            lastConnectAttemptMs = System.currentTimeMillis()
        }
        _state.update {
            it.copy(
                phase = ConnectionPhase.CONNECTING,
                activeMethodId = methodId,
                activeConfigTag = "",
                lastAutoMtu = if (it.activeMethodId == methodId && wasConnecting) it.lastAutoMtu else 0,
                lastPingMs = 0L,
                statusDetail = detail.ifBlank { it.statusDetail },
                errorMessage = null,
            )
        }
    }

    fun setConnected(methodId: String, location: String = "") {
        _state.update {
            it.copy(
                phase = ConnectionPhase.CONNECTED,
                activeMethodId = methodId,
                connectedAtEpochMs = System.currentTimeMillis(),
                serverLocation = location.ifBlank { it.serverLocation },
                statusDetail = "",
                errorMessage = null,
            )
        }
        _ipRefreshSignal.update { it + 1L }
    }

    fun setDisconnecting() {
        _state.update {
            it.copy(
                phase = ConnectionPhase.DISCONNECTING,
                errorMessage = null,
            )
        }
    }

    fun setDisconnected() {
        _state.update {
            it.copy(
                phase = ConnectionPhase.DISCONNECTED,
                connectedAtEpochMs = null,
                serverLocation = "",
                activeConfigTag = "",
                statusDetail = "",
                errorMessage = null,
                lastPingMs = 0L,
            )
        }
        _ipRefreshSignal.update { it + 1L }
    }

    fun setError(message: String) {
        _state.update {
            it.copy(
                phase = ConnectionPhase.ERROR,
                connectedAtEpochMs = null,
                activeConfigTag = "",
                statusDetail = "",
                errorMessage = message,
                lastPingMs = 0L,
            )
        }
    }

    fun updateDetail(detail: String) {
        // Identical writes are a no-op for the user but still recompose the home-screen
        // status row; engines re-emit the same stage often enough for this to matter.
        if (detail == _state.value.statusDetail) return
        _state.update { it.copy(statusDetail = detail) }
    }

    fun updateLocation(location: String) {
        _state.update { it.copy(serverLocation = location) }
    }

    /** Publishes the exact Proton config that actually completed tunnel verification. */
    fun updateActiveConfigTag(tag: String) {
        _state.update { it.copy(activeConfigTag = tag) }
    }

    fun updateAutoMtu(mtu: Int) {
        _state.update { it.copy(lastAutoMtu = mtu) }
    }

    fun updatePingMs(methodId: String, pingMs: Long) {
        val sample = io.aimobix.vpn.model.MethodLatency(pingMs, System.currentTimeMillis())
        _state.update {
            if (it.activeMethodId != methodId ||
                (it.phase != ConnectionPhase.CONNECTED && it.phase != ConnectionPhase.CONNECTING)) it
            else it.copy(lastPingMs = pingMs, methodLatency = it.methodLatency + (methodId to sample))
        }
    }

    fun requestIpRefresh() {
        _ipRefreshSignal.update { it + 1L }
    }

    /**
     * Publishes a method's server list. [methodId] scopes the publish into
     * [serverConfigsByMethod] so a background refresh from ANOTHER method
     * (e.g. Lantern warming up at app start) can never leak its list into
     * the sheet of the method the user is actually looking at.
     */
    fun updateServerConfigs(
        configs: List<ServerConfigItem>,
        selectedTag: String? = null,
        methodId: String? = null,
    ) {
        synchronized(legacySnapshotLock) {
            _serverConfigs.value = configs
            legacySnapshotMethodId = methodId?.takeIf { it.isNotBlank() }
        }
        if (!methodId.isNullOrBlank()) {
            _configsByMethod.update { it + (methodId to configs) }
        }
        if (!selectedTag.isNullOrBlank()) {
            _selectedConfigTag.value = selectedTag
            if (!methodId.isNullOrBlank()) {
                _selectedConfigTagsByMethod.update { it + (methodId to selectedTag) }
            }
        }
    }

    /** Publishes one completed probe without waiting for the rest of its batch. */
    fun updateServerConfig(methodId: String, config: ServerConfigItem) {
        if (methodId.isBlank()) return
        _configsByMethod.update { snapshots ->
            val current = snapshots[methodId].orEmpty()
            val index = current.indexOfFirst { it.tag == config.tag }
            val updated = if (index < 0) {
                current + config
            } else {
                current.toMutableList().also { it[index] = config }
            }
            snapshots + (methodId to updated)
        }
        // Keep the legacy single-list flow scoped to whichever method last published it.
        synchronized(legacySnapshotLock) {
            if (legacySnapshotMethodId == methodId) {
                val current = _serverConfigs.value
                _serverConfigs.value = if (current.any { it.tag == config.tag }) {
                    current.map { if (it.tag == config.tag) config else it }
                } else {
                    current
                }
            }
        }
    }

    /** Last published snapshot for one specific method (empty if never published). */
    fun configsSnapshot(methodId: String): List<ServerConfigItem> =
        _configsByMethod.value[methodId] ?: emptyList()

    fun setTestingConfigs(
        testing: Boolean,
        methodId: String? = null,
        testingTags: Set<String>? = null,
    ) {
        if (methodId.isNullOrBlank()) {
            // Compatibility path for callers without an engine id; new engine code should scope it.
            _isTestingConfigs.value = testing
            synchronized(legacySnapshotLock) {
                _serverConfigs.update { list -> list.map { it.copy(isTesting = testing) } }
            }
            _configsByMethod.update { snapshots ->
                snapshots.mapValues { (_, list) -> list.map { it.copy(isTesting = testing) } }
            }
            return
        }

        val selectedTestingTags = testingTags.orEmpty()
        fun updateRows(list: List<ServerConfigItem>): List<ServerConfigItem> = when {
            testingTags == null -> list.map { it.copy(isTesting = testing) }
            testing -> list.map { item ->
                if (item.tag in selectedTestingTags) item.copy(isTesting = true) else item
            }
            else -> list.map { item ->
                if (item.tag in selectedTestingTags) item.copy(isTesting = false) else item
            }
        }

        _testingConfigsByMethod.update { it + (methodId to testing) }
        _isTestingConfigs.value = _testingConfigsByMethod.value.values.any { it }
        _configsByMethod.update { snapshots ->
            val list = snapshots[methodId] ?: return@update snapshots
            snapshots + (methodId to updateRows(list))
        }
        synchronized(legacySnapshotLock) {
            if (legacySnapshotMethodId == methodId) {
                _serverConfigs.update { list -> updateRows(list) }
            }
        }
    }

    fun setSelectedConfigTag(tag: String, methodId: String? = null) {
        val clean = tag.ifBlank { LanternServers.AUTO_TAG }
        _selectedConfigTag.value = clean
        if (methodId.isNullOrBlank()) {
            synchronized(legacySnapshotLock) {
                _serverConfigs.update { list -> list.map { it.copy(isSelected = it.tag == clean) } }
            }
            _configsByMethod.update { snapshots ->
                snapshots.mapValues { (_, list) -> list.map { it.copy(isSelected = it.tag == clean) } }
            }
            _selectedConfigTagsByMethod.update { tags -> tags.mapValues { clean } }
            return
        }
        _selectedConfigTagsByMethod.update { it + (methodId to clean) }
        _configsByMethod.update { snapshots ->
            val list = snapshots[methodId] ?: return@update snapshots
            snapshots + (methodId to list.map { it.copy(isSelected = it.tag == clean) })
        }
        synchronized(legacySnapshotLock) {
            if (legacySnapshotMethodId == methodId) {
                _serverConfigs.update { list -> list.map { it.copy(isSelected = it.tag == clean) } }
            }
        }
    }

    fun setSingleServerTesting(tag: String, testing: Boolean, methodId: String? = null) {
        if (methodId.isNullOrBlank()) {
            _testingServerTags.update { cur -> if (testing) cur + tag else cur - tag }
            synchronized(legacySnapshotLock) {
                _serverConfigs.update { list ->
                    list.map { if (it.tag == tag) it.copy(isTesting = testing) else it }
                }
            }
            _configsByMethod.update { snapshots ->
                snapshots.mapValues { (_, list) ->
                    list.map { if (it.tag == tag) it.copy(isTesting = testing) else it }
                }
            }
            return
        }

        _testingServerTagsByMethod.update { current ->
            val tags = current[methodId].orEmpty()
            val updated = if (testing) tags + tag else tags - tag
            current + (methodId to updated)
        }
        _testingServerTags.value = _testingServerTagsByMethod.value.values.flatten().toSet()
        _configsByMethod.update { snapshots ->
            val list = snapshots[methodId] ?: return@update snapshots
            snapshots + (methodId to list.map { if (it.tag == tag) it.copy(isTesting = testing) else it })
        }
        synchronized(legacySnapshotLock) {
            if (legacySnapshotMethodId == methodId) {
                _serverConfigs.update { list ->
                    list.map { if (it.tag == tag) it.copy(isTesting = testing) else it }
                }
            }
        }
    }
}
