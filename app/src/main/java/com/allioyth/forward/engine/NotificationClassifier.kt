package com.allioyth.forward.engine

data class ClassificationResult(
    val allowed: Boolean,
    val dropReason: String = "",
    val tag: String = "",
    val isOtp: Boolean = false,
    val isVip: Boolean = false,
    val otpCode: String = "",
    val moneyText: String = "",
    val cleanTitle: String = "",
    val isVoiceNote: Boolean = false,
    val voiceDuration: String = "",
    val isWaPhoto: Boolean = false,
    val isWaDoc: Boolean = false
)

object NotificationClassifier {

    private val BLOCKED_PACKAGES = setOf(
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "com.google.android.apps.youtube.music",
        "com.google.android.apps.youtube.kids",
        "org.telegram.messenger",
        "tw.nekomimi.nekogram",
        "com.allioyth.forward",
        "com.arlosoft.macrodroid",
        "moe.shizuku.privileged.api",
        "com.android.vending",
        "com.android.systemui",
        "android",
        "com.android.settings",
        "com.android.providers.downloads",
        "com.huawei.systemmanager",
        "com.huawei.powergenie",
        "com.huawei.android.launcher"
    )

    private val YT_REGEX = Regex("(youtube|yt music|youtu\\.be|revanced|morphe|newpipe|vanced|netflix|spotify|mxplayer|vlc)", RegexOption.IGNORE_CASE)
    private val NOISE_REGEX = Regex(
        "(headphone|headset|earphone|wired audio|audio accessory|3\\.5\\s*mm|usb debugging|adb debugging|charge only|charging via usb|fast charging|transfer files|displaying over other apps|running in background|power-intensive app|draining battery|wi-fi calling is available|forwarding all calls|tap for more options|tap to turn off|checking for new messages|checking for new calls|whatsapp web is currently active|backing up messages|backup in progress|finished backup|restoring media|waiting for wifi|downloading\\.\\.\\.|download complete|typing\\.\\.\\.|recording audio|recording voice|sending [0-9]+ (files?|photos?|videos?|media)|sending media|new video|subscribed to|live now)",
        RegexOption.IGNORE_CASE
    )
    private val SUMMARY_BODY_REGEX = Regex(
        "^([0-9]+ (new )?messages?( from [0-9]+ chats?)?|[0-9]+ unread messages?|reacted [^ ]+ to .+)$",
        RegexOption.IGNORE_CASE
    )
    private val SYSTEM_TITLE_REGEX = Regex("^(android system|system ui|shizuku|macrodroid|google play services|gbox|allioyth)$", RegexOption.IGNORE_CASE)
    private val MSG_COUNT_SUFFIX = Regex("\\s*\\([0-9]+ ([Nn]ew )?[Mm]essages?\\)\\s*$")

    private val OTP_KEYWORD_REGEX = Regex(
        "((^|[^a-z0-9_])(otp|2fa|cvv|bank)([^a-z0-9_]|$)|one[- ]time|verification|verify your|passcode|security code|login code|auth code|pin code|transaction|debited|credited|cash in|cash out|send money|payment|bkash|nagad|rocket|upay|new sign-in|new login|security alert)",
        RegexOption.IGNORE_CASE
    )
    private val OTP_PATTERN_REGEX = Regex(
        "((code|pin|otp|verify|token)[:#\\s]*[0-9]{4,8}|[0-9]{4,8}[^0-9]{0,20}(otp|code|pin|verify))",
        RegexOption.IGNORE_CASE
    )
    private val OTP_EXTRACT_REGEX = Regex("(otp|code|pin|verify|verification|passcode|token)(\\s+(is|are))?[:#\\s-]*([0-9]{4,8})", RegexOption.IGNORE_CASE)
    private val DIGITS_4_8 = Regex("\\b[0-9]{4,8}\\b")
    private val MONEY_REGEX = Regex("(BDT|Tk|TK|tk|USD|\\$|EUR|GBP|INR|Rs\\.?)\\s*[0-9,]+(\\.[0-9]{1,2})?")

    private val SMS_PKG_REGEX = Regex("^(com\\.android\\.(mms|phone|incallui|server\\.telecom|cellbroadcastreceiver|stk|emergency|dialer|contacts)|com\\.google\\.android\\.(apps\\.messaging|dialer|cellbroadcastreceiver|contacts)|com\\.unisoc\\.phone|com\\.huawei\\.(message|mms|contacts)|com\\.oplus\\.(mms|dialer)|com\\.coloros\\.mms|com\\.samsung\\.android\\.messaging)$", RegexOption.IGNORE_CASE)
    private val SMS_APP_REGEX = Regex("(^|[^a-z0-9_])(messages|messaging|sms|phone|dialer|contacts|sim toolkit|emergency)([^a-z0-9_]|$)", RegexOption.IGNORE_CASE)
    private val SOCIAL_REGEX = Regex("(whatsapp|facebook|messenger|instagram|threads|snapchat|twitter|com\\.twitter|discord|viber|imo|signal|linkedin|reddit|wechat|line|skype|teams|slack|gmail|outlook|yahoo|proton|skitto)", RegexOption.IGNORE_CASE)
    private val IMPORTANT_REGEX = Regex("(^|[^a-z0-9_])(reminder|meeting|delivery|parcel|invoice|missed alarm|low battery|urgent)([^a-z0-9_]|$)", RegexOption.IGNORE_CASE)

    private val OTP_PROMO_REGEX = Regex("(cashback|offer|bonus|validity|recharge now|dial \\*[0-9]+|mega deal|discount|অফার|বোনাস|ক্যাশব্যাক)", RegexOption.IGNORE_CASE)
    private val OTP_REAL_REGEX = Regex("(debited|credited|cash in|cash out|send money|received tk|balance|pin code|(^|[^a-z0-9_])otp([^a-z0-9_]|$)|verification code)", RegexOption.IGNORE_CASE)
    private val SMS_PROMO_REGEX = Regex("(offer|bonus|cashback|validity|gb|mb|minutes|recharge|pack|dial \\*|bundle|অফার|বোনাস|রিচার্জ|ডিসকাউন্ট|জিবি|এমবি|মিনিট|ডায়াল|মেয়াদ|\\*১২১\\*)", RegexOption.IGNORE_CASE)
    private val SOCIAL_PROMO_REGEX = Regex("((special|limited|mega|flash|eid|puja)\\s*(offer|deal|sale|discount)|flat [0-9]+%|up to [0-9]+% off|promo code|coupon code|cashback offer|free giveaway|join (our|this) group|https?://chat\\.whatsapp\\.com|অফার|ডিসকাউন্ট|ক্যাশব্যাক|কুপন|ছাড়)", RegexOption.IGNORE_CASE)

    private val VOICE_NOTE_REGEX = Regex(
        "(voice message|voice note|ভয়েস মেসেজ|ভয়েস মেসেজ|ভয়েস নোট|ভয়েস নোট|audio\\s*\\([0-9]+:[0-9]{2}\\)|^audio\\b|অডিও|🎤|🎙️?|🔊\\s*[0-9]+:[0-9]{2})",
        RegexOption.IGNORE_CASE
    )
    private val WA_PHOTO_REGEX = Regex(
        "(📷|📸|🖼️?|(?:^|:\\s*)(?:[0-9]+\\s+)?(?:photos?|images?|pictures?)\\b|sent a photo|ছবি|ফটো)",
        RegexOption.IGNORE_CASE
    )
    private val WA_DOC_REGEX = Regex(
        "(📄|📎|📃|📑|\\.(pdf|docx?|xlsx?|pptx?|csv|zip|rar|txt)\\b|(?:^|:\\s*)(?:[0-9]+\\s+)?(?:documents?|pdf)\\b|ডকুমেন্ট|ফাইল\\s*\\([0-9]+|\\([0-9]+\\s*pages?\\))",
        RegexOption.IGNORE_CASE
    )
    private val DURATION_REGEX = Regex("[0-9]+:[0-9]{2}")

    fun stripMsgCount(title: String): String {
        val clean = CardFormatter.stripBidi(title)
        return clean.replace(MSG_COUNT_SUFFIX, "").trim().ifBlank { clean }
    }

    fun classify(
        pkg: String,
        appName: String,
        title: String,
        body: String,
        vipRegex: String = "",
        muteRegex: String = "",
        mutedPackages: Set<String> = emptySet(),
        vipPackages: Set<String> = emptySet(),
        mediaMimeType: String = ""
    ): ClassificationResult {
        val bodyTrim = body.trim()
        if (bodyTrim.isBlank()) return ClassificationResult(false, "drop_noise")
        if (pkg in BLOCKED_PACKAGES) return ClassificationResult(false, "drop_noise")

        val tb = "$title | $bodyTrim"
        if (YT_REGEX.containsMatchIn("$appName | $pkg | $title")) {
            return ClassificationResult(false, "drop_yt")
        }
        if (NOISE_REGEX.containsMatchIn(tb) || SUMMARY_BODY_REGEX.matches(bodyTrim) || SYSTEM_TITLE_REGEX.matches(title.trim())) {
            return ClassificationResult(false, "drop_noise")
        }

        val cleanTitle = stripMsgCount(title)
        val isVipPkg = pkg in vipPackages
        val isVip = isVipPkg || (vipRegex.isNotBlank() && runCatching {
            Regex(vipRegex, RegexOption.IGNORE_CASE).containsMatchIn("$cleanTitle | $bodyTrim")
        }.getOrDefault(false))

        if (!isVip) {
            if (pkg in mutedPackages) return ClassificationResult(false, "drop_muted")
            if (muteRegex.isNotBlank()) {
                val muted = runCatching {
                    Regex(muteRegex, RegexOption.IGNORE_CASE).containsMatchIn("$appName | $cleanTitle")
                }.getOrDefault(false)
                if (muted) return ClassificationResult(false, "drop_muted")
            }
        }

        // WhatsApp voice, photo & document checks (supports MessagingStyle MIME type + EN/BN/group-prefixed text)
        val isWa = pkg.equals("com.whatsapp", true) || pkg.equals("com.whatsapp.w4b", true)
        val mimeLow = mediaMimeType.lowercase()
        if (isWa && (mimeLow.startsWith("audio/") || VOICE_NOTE_REGEX.containsMatchIn(bodyTrim))) {
            val dur = DURATION_REGEX.find(bodyTrim)?.value.orEmpty()
            return ClassificationResult(
                allowed = true,
                tag = "SOCIAL",
                isVip = isVip,
                cleanTitle = cleanTitle,
                isVoiceNote = true,
                voiceDuration = dur
            )
        }
        if (isWa && (mimeLow.contains("pdf") || mimeLow.startsWith("application/") || WA_DOC_REGEX.containsMatchIn(bodyTrim))) {
            return ClassificationResult(
                allowed = true,
                tag = "SOCIAL",
                isVip = isVip,
                cleanTitle = cleanTitle,
                isWaDoc = true
            )
        }
        if (isWa && (mimeLow.startsWith("image/") || WA_PHOTO_REGEX.containsMatchIn(bodyTrim))) {
            return ClassificationResult(
                allowed = true,
                tag = "SOCIAL",
                isVip = isVip,
                cleanTitle = cleanTitle,
                isWaPhoto = true
            )
        }

        // OTP / Bank detection
        var isOtp = false
        var otpCode = ""
        var money = ""
        if (OTP_KEYWORD_REGEX.containsMatchIn(tb) || OTP_PATTERN_REGEX.containsMatchIn(tb)) {
            isOtp = true
            otpCode = OTP_EXTRACT_REGEX.find(tb)?.groupValues?.getOrNull(4)
                ?: DIGITS_4_8.find(tb)?.value.orEmpty()
            money = MONEY_REGEX.find(tb)?.value.orEmpty()
        }

        val isSms = SMS_PKG_REGEX.matches(pkg) || SMS_APP_REGEX.containsMatchIn(appName)

        if (isOtp) {
            if (!isVip && otpCode.isBlank() && OTP_PROMO_REGEX.containsMatchIn(tb) && !OTP_REAL_REGEX.containsMatchIn(tb)) {
                return ClassificationResult(false, "drop_promo")
            }
            return ClassificationResult(true, tag = "OTP", isOtp = true, isVip = isVip, otpCode = otpCode, moneyText = money, cleanTitle = cleanTitle)
        }
        if (isSms || tb.contains("missed call", true) || tb.contains("voicemail", true)) {
            if (!isVip && SMS_PROMO_REGEX.containsMatchIn(tb)) {
                return ClassificationResult(false, "drop_promo")
            }
            return ClassificationResult(true, tag = "SMS", isVip = isVip, cleanTitle = cleanTitle)
        }
        if (SOCIAL_REGEX.containsMatchIn("$appName | $pkg")) {
            if (!isVip && SOCIAL_PROMO_REGEX.containsMatchIn(tb)) {
                return ClassificationResult(false, "drop_promo")
            }
            return ClassificationResult(true, tag = "SOCIAL", isVip = isVip, cleanTitle = cleanTitle)
        }
        if (isVip || pkg.contains("calendar", true) || pkg.contains("findmyphone", true) || IMPORTANT_REGEX.containsMatchIn(tb)) {
            return ClassificationResult(true, tag = "IMPORTANT", isVip = isVip, cleanTitle = cleanTitle)
        }

        return ClassificationResult(false, "drop_unmatched")
    }
}
