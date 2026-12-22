package io.aimobix.vpn.engine.dnsscanner

/** Target console/service domain pack to scan against (extensible for future platforms). */
enum class DnsTargetProfile(val key: String, val labelFa: String, val labelEn: String) {
    XBOX_CONSOLE("xbox", "ایکس‌باکس (کنسول)", "Xbox Console"),
}

/** Classification of a verified, clean, non-hijacking DNS resolver. */
enum class DnsCategory {
    ANTI_SANCTION,
    NORMAL,
}

/** Performance grade based on real measured UDP/53 RTT against target console domains. */
enum class DnsPerfGrade(val labelFa: String, val labelEn: String) {
    EXCELLENT("عالی", "Fast"),
    GOOD("خوب", "Good"),
    FAIR("متوسط", "Fair"),
    SLOW("کند", "Slow"),
    ;

    companion object {
        fun fromPingMs(pingMs: Int): DnsPerfGrade = when {
            pingMs in 1..85 -> EXCELLENT
            pingMs in 86..170 -> GOOD
            pingMs in 171..310 -> FAIR
            else -> SLOW
        }
    }
}

/** Single verified DNS result streamed live into the UI as soon as testing completes. */
data class DnsResultItem(
    val ip: String,
    val providerName: String,
    val sourceName: String,
    val category: DnsCategory,
    val pingMs: Int,
    val domainsPassed: Int,
    val domainsTotal: Int,
    val tlsVerified: Boolean,
    val grade: DnsPerfGrade,
    val isTrustedCatalog: Boolean,
)

/** Candidate resolver record loaded from daily-updated internet sources or curated seed. */
data class DnsCandidate(
    val ip: String,
    val providerName: String = "",
    val sourceName: String = "",
    val hintAntiSanction: Boolean = false,
    val isTrustedCatalog: Boolean = false,
)

enum class DnsPreCheckStatus {
    IDLE,
    CHECKING,
    RESPONDING,
    BLOCKED,
}

data class DnsPreCheckResult(
    val status: DnsPreCheckStatus = DnsPreCheckStatus.IDLE,
    val respondedCount: Int = 0,
    val totalChecked: Int = 0,
    val sampleLatencyMs: Int = 0,
)

enum class DnsScanPhase {
    IDLE,
    UPDATING_SOURCES,
    PRECHECKING,
    AWAITING_CONFIRM,
    SCANNING,
    DONE,
}

/**
 * UI snapshot exposed solely by the isolated DNS Scanner engine.
 * Note: Intentionally tracks only the two summary counts requested by the user:
 *  - [respondedCount]: total clean resolvers that answered validly
 *  - [antiSanctionCount]: clean resolvers verified to bypass sanctions for the target domains
 */
data class DnsScannerUiState(
    val phase: DnsScanPhase = DnsScanPhase.IDLE,
    val targetProfile: DnsTargetProfile = DnsTargetProfile.XBOX_CONSOLE,
    val sourcesConnectedCount: Int = 0,
    val catalogSize: Int = 0,
    val lastUpdatedEpochMs: Long = 0L,
    val isUpdatingSources: Boolean = false,
    val preCheck: DnsPreCheckResult = DnsPreCheckResult(),
    val testedCount: Int = 0,
    val totalToTest: Int = 0,
    val respondedCount: Int = 0,
    val antiSanctionCount: Int = 0,
    val antiSanctionResults: List<DnsResultItem> = emptyList(),
    val normalResults: List<DnsResultItem> = emptyList(),
    val statusNote: String = "",
)
