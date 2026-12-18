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

    /** Live server/config list for whichever active method exposes selectable configs (e.g. Lantern). */
    private val _serverConfigs = MutableStateFlow<List<ServerConfigItem>>(emptyList())
    val serverConfigs: StateFlow<List<ServerConfigItem>> = _serverConfigs.asStateFlow()

    /** Per-method snapshots — the UI reads ONLY the entry of the selected method. */
    private val _configsByMethod = MutableStateFlow<Map<String, List<ServerConfigItem>>>(emptyMap())
    val serverConfigsByMethod: StateFlow<Map<String, List<ServerConfigItem>>> = _configsByMethod.asStateFlow()

    private val _isTestingConfigs = MutableStateFlow(false)
    val isTestingConfigs: StateFlow<Boolean> = _isTestingConfigs.asStateFlow()

    private val _selectedConfigTag = MutableStateFlow(LanternServers.AUTO_TAG)
    val selectedConfigTag: StateFlow<String> = _selectedConfigTag.asStateFlow()

    /** Tags currently being latency-tested individually so rows show per-item spinners. */
    private val _testingServerTags = MutableStateFlow<Set<String>>(emptySet())
    val testingServerTags: StateFlow<Set<String>> = _testingServerTags.asStateFlow()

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
                statusDetail = "",
                errorMessage = message,
                lastPingMs = 0L,
            )
        }
    }

    fun updateDetail(detail: String) {
        _state.update { it.copy(statusDetail = detail) }
    }

    fun updateLocation(location: String) {
        _state.update { it.copy(serverLocation = location) }
    }

    fun updateAutoMtu(mtu: Int) {
        _state.update { it.copy(lastAutoMtu = mtu) }
    }

    fun updatePingMs(pingMs: Long) {
        _state.update { it.copy(lastPingMs = pingMs) }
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
        _serverConfigs.value = configs
        if (!methodId.isNullOrBlank()) {
            _configsByMethod.update { it + (methodId to configs) }
        }
        if (!selectedTag.isNullOrBlank()) {
            _selectedConfigTag.value = selectedTag
        }
    }

    /** Last published snapshot for one specific method (empty if never published). */
    fun configsSnapshot(methodId: String): List<ServerConfigItem> =
        _configsByMethod.value[methodId] ?: emptyList()

    fun setTestingConfigs(testing: Boolean) {
        _isTestingConfigs.value = testing
        _serverConfigs.update { list -> list.map { it.copy(isTesting = testing) } }
        _configsByMethod.update { m ->
            m.mapValues { (_, list) -> list.map { it.copy(isTesting = testing) } }
        }
    }

    fun setSelectedConfigTag(tag: String) {
        val clean = tag.ifBlank { LanternServers.AUTO_TAG }
        _selectedConfigTag.value = clean
        _serverConfigs.update { list -> list.map { it.copy(isSelected = it.tag == clean) } }
        _configsByMethod.update { m ->
            m.mapValues { (_, list) -> list.map { it.copy(isSelected = it.tag == clean) } }
        }
    }

    fun setSingleServerTesting(tag: String, testing: Boolean) {
        _testingServerTags.update { cur ->
            if (testing) cur + tag else cur - tag
        }
        _serverConfigs.update { list ->
            list.map { if (it.tag == tag) it.copy(isTesting = testing) else it }
        }
        _configsByMethod.update { m ->
            m.mapValues { (_, list) ->
                list.map { if (it.tag == tag) it.copy(isTesting = testing) else it }
            }
        }
    }
}
