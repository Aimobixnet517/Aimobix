package io.aimobix.vpn.engine.core

/**
 * Curated domestic Iran bypass profile used when Aimobix Smart Routing is enabled.
 *
 * Dual-layer design (matching official getlantern/lantern primitives with ZERO extra permissions):
 *  1. `DOMAIN_SUFFIXES` are seeded into Lantern's built-in sing-box `split-tunnel` rule set
 *     (`policy = "exclude"`), so matching sites resolve via the phone's local Iranian DNS and
 *     route directly out `direct` without hitting the VPN server.
 *     - Format follows `lantern-core/split_tunnel_domain.go` strictly:
 *       * `"*.ir"` canonicalizes to `".ir"` and matches all `*.ir` domains (`.co.ir`, `.gov.ir`, ...).
 *       * Non-`.ir` domains have NO leading dot (`"digikala.com"`) so sing-box matches both the
 *         apex domain and all subdomains (`www.digikala.com`, `api.digikala.com`, ...).
 *  2. `BYPASS_PACKAGES` are excluded directly via `VpnService.Builder.addDisallowedApplication(pkg)`
 *     inside `openTun()` when Smart Routing is ON (no `QUERY_ALL_PACKAGES` permission needed;
 *     uninstalled packages are ignored cleanly). This ensures Iranian banking, payment, rideshare,
 *     shopping, carrier, and local messenger apps work even with hardcoded IPs or cert pinning.
 */
object IranBypassProfile {

    val DOMAIN_SUFFIXES: List<String> = listOf(
        // All Iranian TLDs (*.ir, *.co.ir, *.gov.ir, *.ac.ir, *.org.ir, *.net.ir, *.sch.ir, *.id.ir)
        "*.ir",
        "*.xn--mgba3a4f16a",
        // E-commerce, classifieds & travel
        "digikala.com",
        "dkstatics-public.com",
        "digistyle.com",
        "digipay.com",
        "divarcdn.com",
        "sheypoor.com",
        "torob.com",
        "basalam.com",
        "mrbilit.com",
        "jabama.com",
        "otaghak.com",
        "snapptrip.com",
        "snapp.taxi",
        "snapp.cab",
        "snappmarket.com",
        "snapppay.com",
        "okala.com",
        "banimode.com",
        "khanoumi.com",
        "azki.com",
        "bimito.com",
        // Media, streaming, news & local messengers
        "aparat.com",
        "filimo.com",
        "telewebion.com",
        "eitaa.com",
        "bale.ai",
        "igap.net",
        "gap.im",
        "fidibo.com",
        "taaghche.com",
        "varzesh3.com",
        "tarafdari.com",
        "digiato.com",
        // Banking, payment gateways & fintech (non-.ir)
        "bankmelli.com",
        "mellatbank.com",
        "sb24.com",
        "samanepay.com",
        "behpardakht.com",
        "asanpardakht.net",
        "pasargadbank.com",
        "blubank.com",
        "zarinpal.com",
        "toman.cash",
        "tetherland.com",
        // Telecom, cloud, CDN, maps & app stores (non-.ir)
        "parsonline.com",
        "arvancloud.com",
        "parspack.com",
        "abrha.net",
        "neshan.org",
        "sibapp.com",
        "sibche.com",
        "iranserver.com",
        "kavenegar.com",
    )

    fun tunnelConfig(config: String, enabled: Boolean): String {
        if (!enabled) return config
        val suffixes = DOMAIN_SUFFIXES.joinToString(",") { it.removePrefix("*.") }
        return config.trimEnd() + "\ndirect-domains: '$suffixes'\n"
    }

    val BYPASS_PACKAGES: List<String> = listOf(
        // Superapps, rideshare, delivery & shopping
        "cab.snapp.passenger",
        "cab.snapp.driver",
        "taxi.tap30.passenger",
        "com.digikala",
        "ir.divar",
        "ir.torob",
        "com.sheypoor.mobile",
        "com.basalam.app",
        "ir.alibaba",
        "com.okala.customer",
        "com.snappfood.app",
        // Banking, PSPs, wallets & exchanges
        "ir.bsi.mobilebank",
        "com.bankmellat.mobilebank",
        "ir.bmi.bam",
        "ir.saman.mobilebank",
        "ir.pasargad.mobilebank",
        "com.tejaratbank.mobile",
        "ir.refahbank.mobile",
        "ir.sepahbank.mobile",
        "ir.keshavarzi.mobile",
        "ir.maskanbank.mobile",
        "com.blubank.app",
        "com.saman.blubank",
        "ir.bankino.app",
        "ir.wepod.app",
        "com.bpm.asanpardakht",
        "ir.ap.asanpardakht",
        "com.sibche.aspardproject.app",
        "ir.shaparak.app",
        "ir.top.app",
        "ir.stts.app780",
        "com.mydigipay.app.android",
        "ir.zarinpal.app",
        "ir.nobitex.app",
        // Messengers, media, video, education & maps
        "ir.rubika.messenger",
        "app.rbmain.a",
        "ir.eitaa.messenger",
        "ir.nasim",
        "ir.splus",
        "im.gap.app",
        "net.igap.messenger",
        "ir.medu.shad",
        "com.aparat.app",
        "com.filimo.app",
        "ir.namava.app",
        "ir.filmnet.app",
        "com.telewebion",
        "com.farsitel.bazaar",
        "ir.mservices.market",
        "org.neshan.android",
        "ir.balad.app",
        // Carriers
        "ir.mci.ecareapp",
        "com.mtnirancell.myirancell",
        "ir.rightel.myrightel",
    )

    /** Matches `lantern-core/split_tunnel_domain.go` stored form (`"*.ir"` -> `".ir"`). */
    fun canonicalSuffix(spec: String): String {
        val trimmed = spec.trim().lowercase()
        return if (trimmed.startsWith("*.")) ".${trimmed.removePrefix("*.")}" else trimmed
    }

    /** Parses a JSON string array returned by `Mobile.getSplitTunnelItems("domainSuffix")`. */
    fun parseJsonStringArray(rawJson: String?): Set<String> {
        if (rawJson.isNullOrBlank()) return emptySet()
        return Regex("\"([^\"]+)\"")
            .findAll(rawJson)
            .map { it.groupValues[1].trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    /** Returns only suffixes not already stored in Lantern's split-tunnel rule file. */
    fun missingSuffixes(existingJson: String?): List<String> {
        val existing = parseJsonStringArray(existingJson)
        return DOMAIN_SUFFIXES.filter { spec ->
            canonicalSuffix(spec) !in existing
        }
    }

    /** True when the on-disk `split-tunnel.json` already contains all canonical domain suffixes. */
    fun hasAllCanonicalSuffixes(fileContent: String?): Boolean {
        if (fileContent.isNullOrBlank()) return false
        val lower = fileContent.lowercase()
        return lower.contains("\"version\"") &&
            lower.contains("disable.rule") &&
            DOMAIN_SUFFIXES.all { spec -> lower.contains("\"${canonicalSuffix(spec)}\"") }
    }

    /**
     * Builds a valid `sing-box` `PlainRuleSetCompat` v3 JSON matching `getlantern/radiance`
     * `vpn/split_tunnel.go` (`saveLocked` + `defaultRule`) byte-for-byte in structure so
     * Aimobix can seed all Iranian bypass rules in a single atomic file write before Radiance
     * boots (avoiding 54 separate reloads and zero GitHub rule-set downloads).
     */
    fun buildSplitTunnelJson(enabled: Boolean): String {
        val outerMode = if (enabled) "or" else "and"
        val suffixes = DOMAIN_SUFFIXES.joinToString(",") { "\"${canonicalSuffix(it)}\"" }
        return """{"version":3,"rules":[{"type":"logical","mode":"$outerMode","rules":[{"type":"logical","mode":"and","rules":[{"domain":["disable.rule"]},{"domain":["disable.rule"],"invert":true}]},{"type":"logical","mode":"or","rules":[{"domain_suffix":[$suffixes]}]}]}]}"""
    }
}
