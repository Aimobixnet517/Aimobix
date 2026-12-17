package io.aimobix.vpn.engine.core

import java.util.Locale

/**
 * Pure-Kotlin Iranian app detector matching BOTH Persian and English app names/scripts
 * plus known package IDs and Iranian package prefixes (`ir.*`, `cab.snapp.*`, etc.).
 * Explicitly excludes global apps (Telegram, WhatsApp, Instagram, YouTube, etc.) and Aimobix itself.
 */
object IranianAppsDetector {

    private val KNOWN_PACKAGES: Set<String> = (IranBypassProfile.BYPASS_PACKAGES + listOf(
        "ir.melli.mobilebank",
        "ir.sadad.bam",
        "ir.parsian.mobilebank",
        "ir.ayandeh.bank",
        "ir.shahr.mobilebank",
        "ir.sinabank.mobile",
        "ir.gardeshgari.bank",
        "ir.karafarin.mobilebank",
        "ir.dey.mobilebank",
        "ir.enbank.mobile",
        "ir.postbank.mobile",
        "ir.ttbank.mobile",
        "ir.rqbank.mobile",
        "ir.mehriran.bank",
        "com.saderat.mobilebank",
        "ir.tavan.app",
        "ir.mobinnet.app",
        "ir.shatel.myshatel",
        "ir.asiatech.myasiatech",
        "ir.tci.my",
        "ir.wallex.app",
        "ir.bitpin.app",
        "ir.ramzinex.app",
        "com.abantether.app",
        "ir.ompfinex.app",
        "com.flytoday.app",
        "ir.mrbilit.app",
        "ir.jabama.app",
        "ir.otaghak.app",
        "ir.snappbox.app",
        "ir.snappmarket.app",
        "com.snapppay.app",
        "taxi.tap30.driver",
        "ir.tapsifood",
        "ir.miare.client",
        "ir.alopeyk.customer",
        "ir.tipax.app",
        "ir.post.parcel",
        "ir.ghabzino.app",
        "ir.hamrahcard.app",
        "ir.sekke.app",
        "com.takhfifan.app",
        "ir.technolife.app",
        "ir.emalls.app",
        "ir.zoomit.app",
        "ir.digiato.app",
        "ir.varzesh3.app",
        "ir.tarafdari.app",
        "ir.fidibo.app",
        "com.taaghche.app",
        "com.banimode.app",
        "com.khanoumi.app",
        "com.azki.app",
        "com.bimito.app",
        "ir.paziresh24.app",
        "ir.doctoreto.app",
        "ir.darmankade.app",
        "ir.eitaa.web",
        "ir.soroush.messenger",
        "im.bale.app",
        "ir.bale.messenger",
        "ir.myket.app",
        "ir.cafebazaar.app",
        "ir.sakha.app",
        "ir.gov.my",
        "ir.adleiran.app",
        "ir.sjam.app",
        "ir.rayan.app",
        "ir.pod.app",
        "ir.rubika.app",
        "ir.medu.shad",
        "ir.shatel.mobile",
    )).map { it.lowercase(Locale.US) }.toSet()

    private val EXCLUDED_PACKAGES: Set<String> = setOf(
        "io.aimobix.vpn",
        "io.aimobix.vpn.debug",
        "org.telegram.messenger",
        "com.whatsapp",
        "com.instagram.android",
        "com.google.android.youtube",
        "com.twitter.android",
        "com.zhiliaoapp.musically",
        "com.snapchat.android",
        "com.facebook.katana",
        "com.discord",
        "com.spotify.music",
        "com.netflix.mediaclient",
        "com.openai.chatgpt",
    )

    // Matches Persian/Arabic Unicode script characters inside app names/fonts (e.g. دیجی‌کالا, اسنپ, بانک ملت)
    private val PERSIAN_SCRIPT_REGEX = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\uFB50-\\uFDFF\\uFE70-\\uFEFF]")

    // Exact/prefix Iranian package signatures
    private val IR_PACKAGE_PREFIXES: List<String> = listOf(
        "ir.",
        "com.ir.",
        "cab.snapp.",
        "taxi.tap30.",
        "app.rbmain.",
        "im.gap.",
        "net.igap.",
        "org.neshan.",
    )

    // Persian name keywords (normalized: Arabic Kaf/Yeh unified to Persian)
    private val PERSIAN_KEYWORDS: List<String> = listOf(
        "اسنپ", "تپسی", "دیجی", "دیوار", "ترب", "شیپور", "باسلام", "اکالا", "بانک",
        "همراه بانک", "موبایل بانک", "ملت", "ملی", "سپه", "صادرات", "تجارت", "رفاه",
        "کشاورزی", "مسکن", "پاسارگاد", "سامان", "پارسیان", "آینده", "بلو", "بلوبانک",
        "بانکینو", "ویپاد", "شاپرک", "آپ", "آسان پرداخت", "سکه", "همراه کارت", "زرین پال",
        "نوبیتکس", "والکس", "بیت پین", "رمزینکس", "تتر", "روبیکا", "ایتا", "بله", "سروش",
        "آی‌گپ", "آیگپ", "گپ", "شاد", "آپارات", "فیلیمو", "نماوا", "فیلم نت", "تلوبیون",
        "بازار", "مایکت", "نشان", "بلد", "همراه اول", "ایرانسل", "رایتل", "شاتل", "مخابرات",
        "آسیاتک", "مبین نت", "علی بابا", "مستر بلیط", "جاباما", "اتاقک", "فلایتودی",
        "تخفیفان", "ازکی", "بیمیتو", "خانومی", "بانی مد", "طاقچه", "فیدیبو", "ورزش سه",
        "ورزش۳", "زومیت", "دیجیاتو", "تیپاکس", "پست", "قبضینو", "سجام", "ثنا", "عدالت",
        "پنجره ملی", "دولت", "سخا", "ایران", "فارسی", "تهران", "پارس", "شهروند", "تعاونی",
        "پذیرش", "دکترتو", "درمانکده", "پودرو", "الوپیک", "میاره", "تکنولایف", "ایمالز",
    ).map { normalizePersian(it) }

    // English / transliterated Iranian app tokens (word-boundary safe via tokenization)
    private val ENGLISH_KEYWORDS: Set<String> = setOf(
        "snapp", "snappfood", "snappmarket", "snapppay", "snappbox", "snappcab", "snappdoctor",
        "tapsi", "tap30", "digikala", "digipay", "digistyle", "divar", "torob", "sheypoor",
        "basalam", "okala", "banimode", "khanoumi", "azki", "bimito", "takhfifan", "technolife",
        "emalls", "zoomit", "digiato", "mrbilit", "jabama", "otaghak", "flytoday", "alibaba",
        "mellat", "melli", "sepah", "saderat", "tejarat", "refah", "keshavarzi", "maskan",
        "pasargad", "parsian", "ayandeh", "shahr", "gardeshgari", "karafarin", "enbank",
        "postbank", "mehriran", "resalat", "blubank", "bankino", "wepod", "shaparak",
        "asanpardakht", "hamrahcard", "sekke", "zarinpal", "nobitex", "wallex", "bitpin",
        "ramzinex", "abantether", "ompfinex", "rubika", "eitaa", "bale", "soroush", "igap",
        "aparat", "filimo", "namava", "filmnet", "telewebion", "cafebazaar", "myket",
        "neshan", "balad", "irancell", "myirancell", "rightel", "myrightel", "hamrah",
        "shatel", "asiatech", "mobinnet", "mokhaberat", "varzesh3", "tarafdari", "fidibo",
        "taaghche", "paziresh24", "doctoreto", "darmankade", "tipax", "ghabzino", "alopeyk",
        "miare", "sajam", "sakha", "adleiran", "shad", "iran", "iranian", "persian", "farsi",
        "tehran", "bam", "pod", "pindo", "komodaa", "sibapp", "sibche", "netbarg", "mihmansho",
    )

    // Words that must NOT trigger false positives on global apps (e.g. "snapchat", "whatsapp", "apple")
    private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9]+")

    fun normalizePersian(text: String): String = text
        .replace('ي', 'ی')
        .replace('ى', 'ی')
        .replace('ك', 'ک')
        .replace('\u200C', ' ') // ZWNJ -> space
        .replace(Regex("\\s+"), " ")
        .trim()

    fun isIranianApp(packageName: String, label: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty() || pkg in EXCLUDED_PACKAGES) return false
        if (pkg in KNOWN_PACKAGES) return true
        if (IR_PACKAGE_PREFIXES.any { pkg.startsWith(it) } || pkg.endsWith(".ir")) return true

        val cleanLabel = label.trim()
        if (cleanLabel.isEmpty()) return false

        // 1. Persian / Arabic script matching (Wait: skip global apps whose localized Persian name might match script?
        // No: global apps in EXCLUDED_PACKAGES are already excluded above; check Persian keywords OR any Persian script!)
        if (PERSIAN_SCRIPT_REGEX.containsMatchIn(cleanLabel)) {
            val norm = normalizePersian(cleanLabel)
            if (PERSIAN_KEYWORDS.any { norm.contains(it) }) return true
            // Any app explicitly displaying a Persian-script title that isn't a known global app
            // (Wait: exclude Android system settings/phone/camera which may be localized in Persian!)
            if (!isGenericSystemLabel(norm) && !pkg.startsWith("com.android.") && !pkg.startsWith("com.google.") &&
                !pkg.startsWith("com.samsung.") && !pkg.startsWith("com.miui.") && !pkg.startsWith("com.xiaomi.") &&
                !pkg.startsWith("com.huawei.") && !pkg.startsWith("android.")
            ) {
                return true
            }
        }

        // 2. English/transliterated name tokens (exact word match avoids "snapchat" matching "snapp")
        val labelTokens = cleanLabel.lowercase(Locale.US).split(TOKEN_SPLIT_REGEX).filter { it.length >= 3 }
        if (labelTokens.any { it in ENGLISH_KEYWORDS }) return true
        // Compact match for multi-word English names like "Digi Kala" / "Blu Bank" / "Hamrah Bank"
        val compactLabel = cleanLabel.lowercase(Locale.US).replace(TOKEN_SPLIT_REGEX, "")
        if (compactLabel.contains("digikala") || compactLabel.contains("blubank") ||
            compactLabel.contains("hamrahbank") || compactLabel.contains("mobilebank") ||
            compactLabel.contains("asanpardakht") || compactLabel.contains("bankmellat") ||
            compactLabel.contains("bankmelli") || compactLabel.contains("irancell") ||
            compactLabel.contains("hamrahaval") || compactLabel.contains("zarinpal") ||
            compactLabel.contains("cafebazaar") || compactLabel.contains("varzesh3") ||
            compactLabel.contains("paziresh24") || compactLabel.contains("snappfood")
        ) {
            return true
        }

        // 3. Package segments (e.g. com.blubank.app -> "blubank")
        val pkgTokens = pkg.split(TOKEN_SPLIT_REGEX).filter { it.length >= 4 }
        if (pkgTokens.any { it in ENGLISH_KEYWORDS }) return true

        return false
    }

    private fun isGenericSystemLabel(norm: String): Boolean =
        norm in setOf(
            "تنظیمات", "تلفن", "مخاطبین", "پیام‌ها", "پیامها", "دوربین", "گالری", "تقویم",
            "ساعت", "ماشین حساب", "فایل‌ها", "فایلها", "موسیقی", "یادداشت", "ضبط صدا",
            "آب و هوا", "مرورگر", "فروشگاه", "پخش کننده", "رادیو", "قطب نما",
        )
}
