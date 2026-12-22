package io.aimobix.vpn.engine.dnsscanner

/**
 * Real Microsoft-documented endpoints used directly by Xbox consoles (Series X|S / Xbox One)
 * for sign-in, XSTS authorization, device attestation, store licensing, multiplayer sessions,
 * presence, management, and CDN content delivery — NOT merely the marketing website `xbox.com`.
 *
 * Sources:
 *  - Microsoft GDK Docs: Xbox services authentication & S2S endpoints
 *  - Microsoft Xbox Live Developer Tools (`ClientSettings.cs`)
 *  - Xbox One/Series research wiki (`title.mgt.xboxlive.com/titles/default/endpoints`)
 */
object XboxDomains {

    /** Primary endpoints probed during pre-check and anti-sanction classification. */
    val CORE_CONSOLE_ENDPOINTS: List<String> = listOf(
        "user.auth.xboxlive.com",
        "xsts.auth.xboxlive.com",
        "device.auth.xboxlive.com",
        "title.mgt.xboxlive.com",
        "licensing.mp.microsoft.com",
        "sessiondirectory.xboxlive.com",
    )

    /** Extended Xbox console service endpoints (store, party, profile, presence, updates). */
    val EXTENDED_CONSOLE_ENDPOINTS: List<String> = listOf(
        "title.auth.xboxlive.com",
        "collections.mp.microsoft.com",
        "displaycatalog.mp.microsoft.com",
        "userpresence.xboxlive.com",
        "social.xboxlive.com",
        "profile.xboxlive.com",
        "cert.mgt.xboxlive.com",
        "xflight.xboxlive.com",
        "xbox.ipv6.microsoft.com",
        "dlassets.xboxlive.com",
        "assets1.xboxlive.com",
    )

    /** Full list shown in scope metadata. */
    val ALL_CONSOLE_ENDPOINTS: List<String> = CORE_CONSOLE_ENDPOINTS + EXTENDED_CONSOLE_ENDPOINTS

    /**
     * Benign non-sanctioned control domain queried to verify the resolver actually returns
     * clean internet records (not a dead cache, sinkhole, or ISP hijack).
     */
    const val BENIGN_CONTROL_DOMAIN: String = "www.msftconnecttest.com"

    /** Fast scan subset per candidate resolver: balanced between speed and strict accuracy. */
    val SCAN_TEST_DOMAINS: List<String> = listOf(
        "user.auth.xboxlive.com",
        "xsts.auth.xboxlive.com",
        "device.auth.xboxlive.com",
        "licensing.mp.microsoft.com",
    )

    /** Generates a unique nonexistent hostname per scan to catch NXDOMAIN-hijacking/malware DNS. */
    fun randomNxDomainCanary(nonce: String): String = "aimobix-nx-$nonce.invalid-check.example"
}
