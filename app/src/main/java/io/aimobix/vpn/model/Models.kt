package io.aimobix.vpn.model

enum class AppScreen {
    HOME,
    SETTINGS,
}

enum class AppLanguage(val code: String) {
    FA("fa"),
    EN("en"),
    ;

    val isRtl: Boolean get() = this == FA

    companion object {
        fun fromCode(code: String?): AppLanguage =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: FA
    }
}

enum class ConnectionPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    ERROR,
}

data class VpnRuntimeState(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val activeMethodId: String = "lantern",
    val connectedAtEpochMs: Long? = null,
    val serverLocation: String = "",
    val statusDetail: String = "",
    val errorMessage: String? = null,
    val coreBundled: Boolean = false,
) {
    val isActiveOrTransitioning: Boolean
        get() = phase == ConnectionPhase.CONNECTING ||
            phase == ConnectionPhase.CONNECTED ||
            phase == ConnectionPhase.DISCONNECTING
}

data class VpnMethodDescriptor(
    val id: String,
    val nameFa: String,
    val nameEn: String,
    val subtitleFa: String,
    val subtitleEn: String,
    val engineTag: String,
    val isAvailable: Boolean = true,
    val isComingSoon: Boolean = false,
)

data class IpInfo(
    val ip: String = "",
    val countryCode: String = "",
    val countryName: String = "",
    val city: String = "",
    val latencyMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
)

data class EngineManifest(
    val engineId: String = "lantern",
    val displayName: String = "Lantern",
    val upstreamRepo: String = "getlantern/lantern",
    val upstreamCommit: String = "",
    val upstreamCommitDate: String = "",
    val upstreamReleaseTag: String = "",
    val updatedAt: String = "",
    val latestReleaseUrl: String = "",
    val checksumSha256: String = "",
    val lastCheckedEpochMs: Long = 0L,
    val checksumVerified: Boolean = false,
    val hasNewerCommit: Boolean = false,
    val lastCheckError: String? = null,
)

data class AppSettings(
    val language: AppLanguage = AppLanguage.FA,
    val smartRouting: Boolean = true,
    val autoRefreshIp: Boolean = true,
    val dailyEngineSync: Boolean = true,
    val selectedMethodId: String = "lantern",
)
