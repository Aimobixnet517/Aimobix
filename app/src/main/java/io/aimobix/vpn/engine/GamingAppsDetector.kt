package io.aimobix.vpn.engine

import java.util.Locale

/**
 * Pure-Kotlin installed game & launcher detector (FA/EN + package IDs) for Gaming Mode
 * hybrid split routing (`direct with Iran IP + anti-sanction DNS` vs `tunneled`).
 */
object GamingAppsDetector {

    private val GAME_PACKAGE_EXACT: Set<String> = setOf(
        "com.tencent.ig",
        "com.pubg.krmobile",
        "com.pubg.imobile",
        "com.pubg.newstate",
        "com.activision.callofduty.shooter",
        "com.activision.callofduty.warzone",
        "com.garena.game.codm",
        "com.supercell.clashofclans",
        "com.supercell.clashroyale",
        "com.supercell.brawlstars",
        "com.supercell.squad",
        "com.supercell.hayday",
        "com.supercell.boombeach",
        "com.dts.freefireth",
        "com.dts.freefiremax",
        "com.mobile.legends",
        "com.ea.gp.fifamobile",
        "com.ea.game.pvz2_row",
        "jp.konami.pesam",
        "com.miHoYo.GenshinImpact",
        "com.HoYoverse.hkrpgoversea",
        "com.HoYoverse.Nap",
        "com.roblox.client",
        "com.mojang.minecraftpe",
        "com.epicgames.fortnite",
        "com.epicgames.portal",
        "com.valvesoftware.android.steam.community",
        "com.valvesoftware.steamlink",
        "com.scee.psxandroid",
        "com.microsoft.xboxone.smartglass",
        "com.gamepass",
        "com.riotgames.league.wildrift",
        "com.riotgames.league.teamfighttactics",
        "com.riotgames.mobile.leagueconnect",
        "com.axlebolt.standoff2",
        "com.gameloft.android.ANMP.GloftA9HM",
        "com.gameloft.android.ANMP.GloftDMHM",
        "com.kiloo.subwaysurf",
        "com.innersloth.spacemafia",
        "com.kitkagames.fallbuddies",
        "com.miniclip.eightballpool",
        "com.outfit7.mytalkingtom2",
        "com.firsttouchgames.dls7",
        "com.plarium.raidlegends",
        "com.kabam.marvelbattle",
        "com.fingersoft.hillclimb",
        "com.nekki.shadowfight3",
        "com.nekki.shadowfightarena",
        "com.chess",
        "org.lichess.mobileapp",
        "com.king.candycrushsaga",
    )

    private val GAME_PACKAGE_KEYWORDS: List<String> = listOf(
        ".game.",
        ".games.",
        "pubg",
        "callofduty",
        "codm",
        "clashofclans",
        "clashroyale",
        "brawlstars",
        "freefire",
        "fifamobile",
        "efootball",
        "pesam",
        "genshin",
        "roblox",
        "minecraft",
        "fortnite",
        "wildrift",
        "valorant",
        "standoff",
        "supercell",
        "gameloft",
        "miniclip",
        "valvesoftware",
        "epicgames",
        "riotgames",
        "psxandroid",
        "xboxone",
    )

    private val GAME_LABEL_KEYWORDS_FA_EN: List<String> = listOf(
        "pubg",
        "پابجی",
        "call of duty",
        "کالاف",
        "کلش",
        "clash",
        "brawl stars",
        "براول",
        "free fire",
        "فری فایر",
        "fifa",
        "fc mobile",
        "efootball",
        "pes ",
        "genshin",
        "roblox",
        "روبلاکس",
        "minecraft",
        "ماینکرافت",
        "ماینکرفت",
        "fortnite",
        "فورتنایت",
        "valorant",
        "ولورانت",
        "wild rift",
        "steam",
        "استیم",
        "playstation",
        "پلی‌استیشن",
        "xbox",
        "ایکس‌باکس",
        "standoff",
        "استندآف",
        "mobile legends",
        "موبایل لجند",
        "among us",
        "8 ball pool",
        "stumble guys",
        "dream league",
        "shadow fight",
        "asphalt",
    )

    private val NON_GAME_EXCLUSIONS: Set<String> = setOf(
        "com.whatsapp",
        "org.telegram.messenger",
        "com.instagram.android",
        "com.google.android.youtube",
        "com.android.chrome",
        "io.aimobix.vpn",
        "cab.snapp.passenger",
        "com.digikala",
        "ir.divar",
    )

    fun isGameApp(packageName: String, label: String, hasGameCategory: Boolean = false): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty() || pkg in NON_GAME_EXCLUSIONS) return false
        if (hasGameCategory) return true
        if (pkg in GAME_PACKAGE_EXACT) return true
        if (GAME_PACKAGE_KEYWORDS.any { pkg.contains(it) }) return true
        val normLabel = label.trim().lowercase(Locale.US)
        if (normLabel.isNotEmpty() && GAME_LABEL_KEYWORDS_FA_EN.any { normLabel.contains(it) }) return true
        return false
    }
}
