package com.allioyth.forward.engine

import android.Manifest
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.CallLog
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.allioyth.forward.data.AllioythDb
import com.allioyth.forward.data.ConfigStore
import com.allioyth.forward.receiver.AllioythDeviceAdmin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class NotificationMediaHint(
    val mimeType: String = "",
    val dataUri: Uri? = null,
    val pictureBitmap: Bitmap? = null
)

data class ActiveCallState(
    val startMs: Long,
    val startTime12: String,
    val callType: String,
    @Volatile var caller: ResolvedCaller,
    @Volatile var messageId: Long = 0L
)

class AllioythEngine(
    private val context: Context,
    private val config: ConfigStore,
    private val db: AllioythDb
) {
    val api = TelegramApi()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activeGsmCall: ActiveCallState? = null
    private val activeVoipCalls = ConcurrentHashMap<String, ActiveCallState>()
    private val mediaInFlight = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastDialerHintNumber: String? = null
    @Volatile
    private var lastDialerHintMs: Long = 0L

    @Volatile
    private var lastSimMissedMs: Long = 0L
    @Volatile
    private var lastSimMissedDigits: String = ""

    @Volatile
    private var alarmRingtone: Ringtone? = null

    private val voipPkgs = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "com.facebook.orca", "com.facebook.mlite",
        "com.imo.android.imoim", "com.viber.voip", "com.discord", "org.thoughtcrime.securesms"
    )
    private val dialerPkgs = setOf(
        "com.android.incallui", "com.android.dialer", "com.google.android.dialer",
        "com.huawei.contacts", "com.android.contacts", "com.oplus.dialer",
        "com.android.server.telecom", "com.samsung.android.incallui"
    )

    fun hintDialerNumber(raw: String?) {
        val extracted = raw?.let { CardFormatter.extractPhoneNumber(it) } ?: return
        lastDialerHintNumber = extracted
        lastDialerHintMs = System.currentTimeMillis()
    }

    private fun recentDialerHint(): String? {
        val num = lastDialerHintNumber ?: return null
        return if ((System.currentTimeMillis() - lastDialerHintMs) <= 30_000L) num else null
    }

    private fun md5(input: String): String =
        MessageDigest.getInstance("MD5").digest(input.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun time12(): String = SimpleDateFormat("h:mm a", Locale.US).format(Date())

    fun getTelemetry(): DeviceTelemetry {
        val bm = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bm?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bm?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val plugged = bm?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val isCharging = plugged != 0
        val src = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "AC Charger"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
            else -> "Battery"
        }
        val tempTenths = bm?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val tempStr = if (tempTenths > 0) String.format(Locale.US, "%.1f°C", tempTenths / 10.0) else "N/A"
        return DeviceTelemetry(config.deviceName, pct, isCharging, tempStr, src)
    }

    private fun isQuiet(): Boolean =
        CardFormatter.isQuietHour(config.quietHoursEnabled, config.quietStartHour, config.quietEndHour)

    fun resolveCallerLocal(rawName: String?, rawNumber: String?): ResolvedCaller {
        var name = CardFormatter.stripBidi(rawName.orEmpty())
        var num = CardFormatter.stripBidi(rawNumber.orEmpty())

        if (num.isBlank() && CardFormatter.isPhoneLike(name)) {
            num = name
            name = ""
        }

        // Treat Unknown/Private/numeric-equal call_name as unresolved
        if (CardFormatter.isGenericOrUnknownSender(name)) {
            name = ""
        } else if (name.isNotBlank() && num.isNotBlank() && CardFormatter.isPhoneLike(name)) {
            val nd = name.filter { it.isDigit() }
            val pd = num.filter { it.isDigit() }
            if (nd == pd || (nd.length >= 10 && pd.length >= 10 && nd.takeLast(10) == pd.takeLast(10))) {
                name = ""
            }
        }
        if (name.isNotBlank()) {
            return ResolvedCaller(name, num, if (num.isNotBlank()) CallerSource.CONTACTS else CallerSource.NONE)
        }
        if (num.isNotBlank()) {
            val contact = ContactsHelper.lookupContactName(context, num)
            if (!contact.isNullOrBlank()) {
                return ResolvedCaller(contact, num, CallerSource.CONTACTS)
            }
            val digits = num.filter { it.isDigit() }
            if (digits.length in 7..15) {
                val cached = db.getTcCache(digits)
                if (cached != null && cached.name != "NOTFOUND") {
                    return ResolvedCaller(cached.name, num, CallerSource.TRUECALLER, cached.carrier, cached.spamScore)
                }
            }
            // Unsaved number -> display the actual number directly (never "Unknown")
            return ResolvedCaller(num, num, CallerSource.NONE)
        }
        return ResolvedCaller("Private Number", "", CallerSource.NONE)
    }

    // --- Delivery helper with automatic offline queue ---
    private fun deliverOrQueue(payload: JSONObject, method: String = "sendMessage"): Pair<Int, Long> {
        val json = payload.toString()
        val res = api.postTelegram(config.botToken, method, json)
        if (res.code == 200) {
            return 200 to TelegramApi.extractMessageId(res.body)
        }
        if ((res.code == 0 || res.code == 429 || res.code >= 500) && method == "sendMessage") {
            db.enqueue(method, json)
            db.addLog("WARN", "Queue", "Queued offline/transient (HTTP ${res.code})")
        } else if (res.code in 400..499) {
            db.addLog("ERR", "Telegram", "HTTP ${res.code}: ${res.body.take(80)}")
        }
        return res.code to 0L
    }

    // --- WhatsApp Satellite Mode (inspired by Satelite_Whatsapp_Hub_v3, 100% native RemoteInput!) ---
    private fun isAuthorizedSatelliteSender(senderTitle: String, resolved: ResolvedCaller?): Boolean {
        val allowedRaw = config.waSatelliteSenders.trim()
        if (allowedRaw.isBlank()) return false
        val tokens = allowedRaw.split(",", ";", "\n").map { it.trim() }.filter { it.isNotBlank() }
        if (tokens.isEmpty()) return false
        val candNames = listOfNotNull(
            senderTitle.takeIf { it.isNotBlank() },
            resolved?.displayName?.takeIf { it.isNotBlank() },
            resolved?.rawNumber?.takeIf { it.isNotBlank() }
        )
        for (tok in tokens) {
            val tokDigits = tok.filter { it.isDigit() }
            for (cand in candNames) {
                if (cand.equals(tok, true) || cand.contains(tok, true)) return true
                val candDigits = cand.filter { it.isDigit() }
                if (tokDigits.length >= 7 && candDigits.length >= 7) {
                    if (tokDigits.takeLast(10) == candDigits.takeLast(10)) return true
                }
            }
        }
        return false
    }

    private fun tryHandleWhatsAppSatelliteCommand(
        pkg: String,
        senderTitle: String,
        body: String,
        resolved: ResolvedCaller?,
        replyAction: PendingReplyAction?
    ): Boolean {
        if (!config.waSatelliteEnabled || replyAction == null) return false
        if (!pkg.equals("com.whatsapp", true) && !pkg.equals("com.whatsapp.w4b", true)) return false
        if (!isAuthorizedSatelliteSender(senderTitle, resolved)) return false

        val cmd = body.trim().uppercase(Locale.US)
        val replyText: String = when (cmd) {
            "PING" -> "Pong! ${config.deviceName} alive (${time12()})."
            "BATTERY", "STATUS" -> {
                val t = getTelemetry()
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                val freeMb = mi.availMem / (1024 * 1024)
                val totalMb = mi.totalMem / (1024 * 1024)
                "${t.deviceName} | Battery: ${t.batteryPct}% (${t.powerSource}) | Temp: ${t.tempC} | RAM: $freeMb/$totalMb MB | Queue: ${db.queueCount()}"
            }
            "LOCATION" -> buildPlainLocationText()
            "MISSED" -> buildPlainRecentCallsText()
            "HEALTH" -> {
                val nlOk = if (isNotificationListenerEnabled()) "OK" else "OFF"
                val batOk = if (isBatteryWhitelistEnabled()) "Exempt" else "Optimized"
                "${config.deviceName} Health | Notif: $nlOk | Battery: $batOk | Queue: ${db.queueCount()} | Dead: ${db.deadLetterCount()}"
            }
            "RING" -> {
                startLoudRing()
                "Ringing loudly on ${config.deviceName}. Send STOPRING to stop."
            }
            "STOPRING" -> {
                stopLoudRing()
                "Alarm ring stopped on ${config.deviceName}."
            }
            "QUIET ON" -> {
                config.quietHoursEnabled = true
                "Smart Quiet Hours enabled (${config.quietStartHour}:00–${config.quietEndHour}:00)."
            }
            "QUIET OFF" -> {
                config.quietHoursEnabled = false
                "Smart Quiet Hours disabled."
            }
            else -> return false
        }

        val ok = ReplyRegistry.sendReply(context, replyAction, replyText)
        db.addLog(if (ok) "OK" else "WARN", "Satellite", "WA cmd $cmd -> ${if (ok) "replied" else "failed"}")
        return true
    }

    // --- 1. Incoming Notification ---
    fun handleNotification(
        pkg: String,
        appName: String,
        title: String,
        body: String,
        isOngoing: Boolean,
        replyAction: PendingReplyAction? = null,
        mediaHint: NotificationMediaHint? = null
    ) {
        if (!config.forwardingEnabled || !config.isConfigured()) return
        scope.launch {
            val cleanRawTitle = CardFormatter.stripBidi(title)
            val cleanRawBody = CardFormatter.stripBidi(body)
            val tb = "$cleanRawTitle | $cleanRawBody"

            // VoIP & dialer active call detection (allows ongoing notifications)
            if (pkg in voipPkgs || pkg in dialerPkgs) {
                val isCallTxt = Regex("(ongoing|incoming|active|video|voice) call|ringing|dialing", RegexOption.IGNORE_CASE).containsMatchIn(tb) &&
                    !Regex("missed (voice |video )?call", RegexOption.IGNORE_CASE).containsMatchIn(tb)
                if (isCallTxt) {
                    if (pkg in dialerPkgs) {
                        val dialNum = CardFormatter.extractPhoneNumber(cleanRawTitle)
                            ?: CardFormatter.extractPhoneNumber(cleanRawBody)
                        if (dialNum != null) hintDialerNumber(dialNum)
                        return@launch
                    }
                    handleVoipStart(pkg, appName, cleanRawTitle, tb)
                    return@launch
                }
            }
            if (isOngoing) return@launch
            if (cleanRawBody.isBlank()) return@launch

            // #1 Duplicate Missed Call Card Suppression (dialer notification right after CallStateReceiver)
            val isMissedNotif = (pkg in dialerPkgs || tb.contains("missed call", true)) &&
                Regex("missed (voice |video )?call", RegexOption.IGNORE_CASE).containsMatchIn(tb)
            if (isMissedNotif && (System.currentTimeMillis() - lastSimMissedMs) <= 25_000L) {
                val notifDigits = (CardFormatter.extractPhoneNumber(cleanRawTitle)
                    ?: CardFormatter.extractPhoneNumber(cleanRawBody))?.filter { it.isDigit() }.orEmpty()
                val sameOrRecent = lastSimMissedDigits.isBlank() || notifDigits.isBlank() ||
                    lastSimMissedDigits.takeLast(10) == notifDigits.takeLast(10)
                if (sameOrRecent) {
                    db.recordStat("drop_dedup", appName)
                    db.addLog("BLOCK", "Dedup", "Suppressed duplicate dialer missed-call card")
                    return@launch
                }
            }

            val cls = NotificationClassifier.classify(
                pkg = pkg,
                appName = appName,
                title = cleanRawTitle,
                body = cleanRawBody,
                vipRegex = config.vipRegex,
                muteRegex = config.muteRegex,
                mutedPackages = config.mutedPackages,
                vipPackages = config.vipPackages,
                mediaMimeType = mediaHint?.mimeType.orEmpty()
            )
            if (!cls.allowed) {
                db.recordStat(cls.dropReason, appName)
                db.addLog("BLOCK", appName, "${cls.dropReason}: ${cleanRawTitle.take(30)}")
                return@launch
            }

            // Resolve phone number from title, generic/unknown title + body, or recent CallLog (for missed-call notifs)
            val extractedNum: String? = when {
                CardFormatter.isPhoneLike(cls.cleanTitle) -> cls.cleanTitle
                CardFormatter.isGenericOrUnknownSender(cls.cleanTitle) -> {
                    CardFormatter.extractPhoneNumber(cleanRawBody)
                        ?: if (pkg in dialerPkgs || tb.contains("missed call", true)) {
                            ContactsHelper.lookupRecentCallLog(context, 35L)?.number
                        } else null
                }
                else -> null
            }

            val resolvedSender = if (!extractedNum.isNullOrBlank()) {
                resolveCallerLocal("", extractedNum)
            } else null

            val effectiveSenderTitle = when {
                resolvedSender != null && resolvedSender.displayName.isNotBlank() -> resolvedSender.displayName
                !extractedNum.isNullOrBlank() -> extractedNum
                else -> cls.cleanTitle
            }

            // Check WhatsApp Satellite Remote Commands before forwarding
            if (tryHandleWhatsAppSatelliteCommand(pkg, effectiveSenderTitle, cleanRawBody, resolvedSender, replyAction)) {
                return@launch
            }

            // #12 Smart Away Auto-Reply (1:1 non-OTP chats only, 4-hour per-sender cooldown)
            if (!cls.isOtp && replyAction != null) {
                tryHandleAwayAutoReply(pkg, effectiveSenderTitle, replyAction)
            }

            // WhatsApp Playable Voice Forwarding + Optional Voice-to-Text
            if (cls.isVoiceNote) {
                if (!tryAcquireMediaSlot("voice|$pkg|$effectiveSenderTitle|$cleanRawBody")) {
                    db.recordStat("drop_dedup", appName)
                    return@launch
                }
                handleWhatsAppVoiceNote(pkg, appName, cls, resolvedSender, effectiveSenderTitle, replyAction, mediaHint)
                return@launch
            }

            // #1 Forward WhatsApp Photos to Telegram
            if (cls.isWaPhoto && config.forwardWaPhotos) {
                if (!tryAcquireMediaSlot("photo|$pkg|$effectiveSenderTitle|$cleanRawBody")) {
                    db.recordStat("drop_dedup", appName)
                    return@launch
                }
                handleWhatsAppPhoto(pkg, appName, cleanRawBody, resolvedSender, effectiveSenderTitle, replyAction, cls.isVip, mediaHint)
                return@launch
            }

            // #13 Forward WhatsApp PDFs & Documents to Telegram
            if (cls.isWaDoc && config.forwardWaDocs) {
                if (!tryAcquireMediaSlot("doc|$pkg|$effectiveSenderTitle|$cleanRawBody")) {
                    db.recordStat("drop_dedup", appName)
                    return@launch
                }
                handleWhatsAppDocument(pkg, appName, cleanRawBody, resolvedSender, effectiveSenderTitle, replyAction, cls.isVip, mediaHint)
                return@launch
            }

            // Dedup (60s) & Repeat Spam (15m)
            val khash = md5("$appName|$effectiveSenderTitle|$cleanRawBody")
            if (db.isDuplicateAndMark(khash)) {
                db.recordStat("drop_dedup", appName)
                return@launch
            }
            if (!cls.isOtp && !cls.isVip) {
                val normBody = cleanRawBody.lowercase().replace(Regex("\\s+"), " ").trim()
                if (normBody.length >= 12 && db.isRepeatedSpamAndMark(md5(normBody))) {
                    db.recordStat("drop_repeat", appName)
                    return@launch
                }
            }

            val telemetry = getTelemetry()
            val simTag = if (cls.tag == "SMS" || cls.tag == "OTP") ContactsHelper.getActiveSimBadge(context) else ""
            val footer = CardFormatter.minimalFooter(telemetry, simTag)
            val vipBadge = if (cls.isVip) "  ⭐ <b>VIP</b>" else ""
            val hdr = CardFormatter.appHeader(appName, cls.tag)
            val senderHtml = CardFormatter.formatNotifSenderHtml(effectiveSenderTitle, cls.tag, resolvedSender)
            val clippedBody = if (cleanRawBody.length > 2400) cleanRawBody.take(2400) + "..." else cleanRawBody

            // #14 Optional Auto-Translate for non-English scripts
            val translatedLine = if (config.autoTranslateEnabled && config.geminiApiKey.isNotBlank() &&
                !cls.isOtp && CardFormatter.needsTranslation(clippedBody)
            ) {
                val tr = api.translateToEnglishGemini(clippedBody, config.geminiApiKey, config.geminiModel)
                if (tr.isNotBlank()) "\n\n🌐 <i>${CardFormatter.esc(tr)}</i>" else ""
            } else ""

            val bodyHtml = CardFormatter.tidyLinksHtml(clippedBody) + translatedLine

            // Layout B: OTP / Bank Spotlight (ALWAYS fresh loud sendMessage)
            if (cls.isOtp) {
                val spotParts = mutableListOf<String>()
                if (cls.otpCode.isNotBlank()) spotParts.add("🔑 <code>${CardFormatter.esc(cls.otpCode)}</code>")
                if (cls.moneyText.isNotBlank()) spotParts.add("💳 <b>${CardFormatter.esc(cls.moneyText)}</b>")
                val spot = spotParts.joinToString("   ·   ")
                val bqOpen = if (clippedBody.length > 240) "<blockquote expandable>" else "<blockquote>"
                val msg = if (spot.isNotBlank()) {
                    "$hdr$vipBadge\n$senderHtml\n\n$spot\n\n$bqOpen$bodyHtml</blockquote>\n\n$footer"
                } else {
                    "$hdr$vipBadge\n$senderHtml\n\n$bqOpen$bodyHtml</blockquote>\n\n$footer"
                }
                val payload = CardFormatter.buildSendPayload(config.chatId, msg, silent = false)
                val (code, mid) = deliverOrQueue(payload)
                if (code == 200) {
                    if (replyAction != null && mid > 0L) {
                        ReplyRegistry.register(mid, ReplyTarget(pkg, appName, effectiveSenderTitle, replyAction))
                    }
                    db.recordStat("sent_live", appName)
                    db.addLog("OK", "OTP", "$effectiveSenderTitle (${cls.otpCode.ifBlank { "Alert" }})")
                }
                return@launch
            }

            // #8 1-Tap Mute Button on non-OTP, non-VIP cards
            val muteTargetKey = effectiveSenderTitle.substringBefore(":").trim().ifBlank { appName }
            val muteKb = if (config.showMuteButton && !cls.isVip) CardFormatter.muteCardMarkup(muteTargetKey) else null

            // Layout A + 90s Live Burst Grouping
            val tkey = md5("$appName|$effectiveSenderTitle")
            val active = db.getActiveThread(tkey)
            if (active != null) {
                val lastLine = active.accHtml.lines().lastOrNull()?.removePrefix("▸ ")?.removePrefix("• ")
                if (lastLine == bodyHtml) {
                    db.recordStat("drop_dedup", appName)
                    return@launch
                }
                val newAcc = if (active.msgCount == 1) "▸ ${active.accHtml}\n▸ $bodyHtml" else "${active.accHtml}\n▸ $bodyHtml"
                if (newAcc.length <= 3000) {
                    val newCnt = active.msgCount + 1
                    val bqOpen = if (newCnt >= 4 || newAcc.length > 240) "<blockquote expandable>" else "<blockquote>"
                    val editMsg = "$hdr  ·  <code>$newCnt msgs</code>$vipBadge\n$senderHtml\n\n$bqOpen$newAcc</blockquote>\n\n$footer"
                    val editPayload = CardFormatter.buildSendPayload(config.chatId, editMsg, replyMarkup = muteKb, editMessageId = active.messageId)
                    val res = api.postTelegram(config.botToken, "editMessageText", editPayload.toString())
                    if (res.code == 200) {
                        if (replyAction != null) {
                            ReplyRegistry.register(active.messageId, ReplyTarget(pkg, appName, effectiveSenderTitle, replyAction))
                        }
                        db.upsertThread(tkey, active.messageId, newCnt, newAcc)
                        db.recordStat("edited_live", appName)
                        db.addLog("OK", appName, "Merged ($newCnt): $effectiveSenderTitle")
                        return@launch
                    }
                }
            }

            val silent = isQuiet() && !cls.isVip
            val bqOpen = if (clippedBody.length > 240) "<blockquote expandable>" else "<blockquote>"
            val msg = "$hdr$vipBadge\n$senderHtml\n\n$bqOpen$bodyHtml</blockquote>\n\n$footer"
            val payload = CardFormatter.buildSendPayload(config.chatId, msg, silent = silent, replyMarkup = muteKb)
            val (code, mid) = deliverOrQueue(payload)
            if (code == 200) {
                if (replyAction != null && mid > 0L) {
                    ReplyRegistry.register(mid, ReplyTarget(pkg, appName, effectiveSenderTitle, replyAction))
                }
                if (mid > 0L) db.upsertThread(tkey, mid, 1, bodyHtml)
                db.recordStat("sent_live", appName)
                db.addLog("OK", appName, "$effectiveSenderTitle: ${clippedBody.take(50)}")
            }
        }
    }

    private fun tryAcquireMediaSlot(slotKey: String): Boolean {
        val now = System.currentTimeMillis()
        // Prune stale entries > 60s
        if (mediaInFlight.size > 40) {
            mediaInFlight.entries.removeIf { now - it.value > 60_000L }
        }
        val prev = mediaInFlight[slotKey]
        if (prev != null && (now - prev) < 12_000L) return false
        mediaInFlight[slotKey] = now
        return true
    }

    // --- #12 Smart Away Auto-Reply (4-hour per-sender cooldown, 1:1 chats only) ---
    private val awaySentMap = ConcurrentHashMap<String, Long>()

    private fun tryHandleAwayAutoReply(pkg: String, senderTitle: String, replyAction: PendingReplyAction) {
        if (!config.awayModeEnabled) return
        val msg = config.awayMessage.trim()
        if (msg.isBlank()) return
        // Skip group chats ("Group: Sender") so we never spam groups
        if (senderTitle.contains(":")) return
        val key = "$pkg|${senderTitle.lowercase(Locale.US)}"
        val now = System.currentTimeMillis()
        val last = awaySentMap[key] ?: 0L
        if (now - last < 4 * 3_600_000L) return
        awaySentMap[key] = now
        val ok = ReplyRegistry.sendReply(context, replyAction, msg)
        if (ok) {
            db.addLog("OK", "Away", "Auto-replied to $senderTitle")
        }
    }

    // --- 3-Tier WhatsApp Media Acquisition (Notification URI -> Direct Storage -> MediaStore / Bitmap) ---
    private data class AcquiredMedia(val file: File, val displayName: String, val isTempCache: Boolean)

    private suspend fun waitForStableDirectFile(finder: () -> File?, attempts: Int = 12): File? {
        for (i in 0 until attempts) {
            if (i > 0) delay(1200L) else delay(350L)
            val cand = finder() ?: continue
            val len1 = cand.length()
            if (len1 < 100L) continue
            delay(450L)
            val len2 = cand.length()
            if (len2 == len1 && !db.isVoiceSeenAndMark(cand.absolutePath)) {
                return cand
            }
        }
        return null
    }

    private suspend fun acquireWhatsAppMedia(
        kind: String, // "photo" | "doc" | "audio"
        mediaHint: NotificationMediaHint?,
        directFinder: () -> File?
    ): AcquiredMedia? {
        // Tier 1: Direct notification content:// URI (works even without storage permission!)
        val hintUri = mediaHint?.dataUri
        if (hintUri != null && !db.isVoiceSeen(hintUri.toString())) {
            val fallbackExt = when (kind) {
                "photo" -> "jpg"
                "audio" -> "ogg"
                else -> "pdf"
            }
            val copied = ContactsHelper.copyContentUriToCache(context, hintUri, "notif_$kind", fallbackExt)
            if (copied != null && !db.isVoiceSeenAndMark(copied.uniqueKey)) {
                return AcquiredMedia(copied.file, copied.displayName, isTempCache = true)
            }
        }

        // Tier 2: Direct filesystem scan across WhatsApp / WA Business / Private folders (up to ~18s)
        val direct = waitForStableDirectFile(directFinder, attempts = 11)
        if (direct != null) {
            return AcquiredMedia(direct, direct.name, isTempCache = false)
        }

        // Tier 3: MediaStore ContentResolver fallback (handles OEM scoped-storage quirks)
        val ms = ContactsHelper.findLatestWhatsAppViaMediaStore(context, kind, maxAgeSec = 300L) { db.isVoiceSeen(it) }
        if (ms != null && !db.isVoiceSeenAndMark(ms.uniqueKey)) {
            return AcquiredMedia(ms.file, ms.displayName, isTempCache = true)
        }

        // Tier 4 (Photos only): Notification EXTRA_PICTURE bitmap fallback (zero storage permission needed!)
        val bmp = mediaHint?.pictureBitmap
        if (kind == "photo" && bmp != null && !bmp.isRecycled) {
            val tmp = File(context.cacheDir, "wa_bmp_${System.currentTimeMillis()}.jpg")
            val ok = runCatching {
                tmp.outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 92, out) }
            }.getOrDefault(false)
            if (ok && tmp.length() > 128L) {
                return AcquiredMedia(tmp, "photo.jpg", isTempCache = true)
            }
            runCatching { tmp.delete() }
        }
        return null
    }

    // --- #1 Forward WhatsApp Photos to Telegram ---
    private suspend fun handleWhatsAppPhoto(
        pkg: String,
        appName: String,
        rawBody: String,
        resolved: ResolvedCaller?,
        senderLabel: String,
        replyAction: PendingReplyAction?,
        isVip: Boolean,
        mediaHint: NotificationMediaHint? = null
    ) {
        val telemetry = getTelemetry()
        val senderHtml = CardFormatter.formatNotifSenderHtml(senderLabel, "SOCIAL", resolved)
        val extraText = rawBody.replace(Regex("^(📷|📸|🖼️?)\\s*(Photo|ছবি|ফটো)?\\s*", RegexOption.IGNORE_CASE), "").trim()
            .takeIf { !it.equals("Photo", true) && !it.equals("Image", true) && it != "ছবি" }.orEmpty()
        val muteKb = if (config.showMuteButton && !isVip) CardFormatter.muteCardMarkup(senderLabel.substringBefore(":").trim()) else null

        val acquired = acquireWhatsAppMedia("photo", mediaHint) {
            ContactsHelper.findLatestWhatsAppPhoto(300L) { db.isVoiceSeen(it) }
        }

        if (acquired != null) {
            try {
                val caption = buildString {
                    append("🖼️ <b>PHOTO</b>  ·  <i>${CardFormatter.esc(appName)}</i>\n$senderHtml")
                    if (extraText.isNotBlank()) append("\n\n<blockquote>${CardFormatter.esc(extraText.take(360))}</blockquote>")
                    append("\n\n${CardFormatter.minimalFooter(telemetry)}")
                }
                var res = api.sendPhoto(config.botToken, config.chatId, acquired.file, caption, muteKb)
                // If Telegram sendPhoto rejects format/aspect (HTTP 400), automatically retry as sendDocument!
                if (res.code == 400) {
                    res = api.sendDocument(config.botToken, config.chatId, acquired.file, caption, muteKb, acquired.displayName)
                }
                if (res.code == 200) {
                    val mid = TelegramApi.extractMessageId(res.body)
                    if (replyAction != null && mid > 0L) {
                        ReplyRegistry.register(mid, ReplyTarget(pkg, appName, senderLabel, replyAction))
                    }
                    db.recordStat("sent_live", appName)
                    db.addLog("OK", "Photo", "$senderLabel (${acquired.displayName})")
                    return
                } else {
                    db.addLog("ERR", "Photo", "Upload HTTP ${res.code}: ${res.body.take(80)}")
                }
            } finally {
                if (acquired.isTempCache) runCatching { acquired.file.delete() }
            }
        }

        // Fallback text card with clear actionable hint
        val note = when {
            !hasVoiceStoragePermission() -> "📷 Photo (grant Voice/Media Files Access on Home tab to forward photos)"
            else -> "${rawBody.ifBlank { "📷 Photo" }} (enable WhatsApp Media Auto-Download so file saves to phone)"
        }
        val msg = "🖼️ <b>PHOTO</b>  ·  <i>${CardFormatter.esc(appName)}</i>\n$senderHtml\n\n<blockquote>${CardFormatter.esc(note)}</blockquote>\n\n${CardFormatter.minimalFooter(telemetry)}"
        val (code, mid) = deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = isQuiet() && !isVip, replyMarkup = muteKb))
        if (code == 200) {
            if (replyAction != null && mid > 0L) ReplyRegistry.register(mid, ReplyTarget(pkg, appName, senderLabel, replyAction))
            db.recordStat("sent_live", appName)
            db.addLog("WARN", "Photo", "Fallback card ($senderLabel — file not found)")
        }
    }

    // --- #13 Forward WhatsApp PDFs & Documents to Telegram ---
    private suspend fun handleWhatsAppDocument(
        pkg: String,
        appName: String,
        rawBody: String,
        resolved: ResolvedCaller?,
        senderLabel: String,
        replyAction: PendingReplyAction?,
        isVip: Boolean,
        mediaHint: NotificationMediaHint? = null
    ) {
        val telemetry = getTelemetry()
        val senderHtml = CardFormatter.formatNotifSenderHtml(senderLabel, "SOCIAL", resolved)
        val muteKb = if (config.showMuteButton && !isVip) CardFormatter.muteCardMarkup(senderLabel.substringBefore(":").trim()) else null

        val acquired = acquireWhatsAppMedia("doc", mediaHint) {
            ContactsHelper.findLatestWhatsAppDocument(300L) { db.isVoiceSeen(it) }
        }

        if (acquired != null) {
            try {
                val kbSize = (acquired.file.length() / 1024L).coerceAtLeast(1L)
                val sizeLabel = if (kbSize >= 1024L) String.format(Locale.US, "%.1f MB", kbSize / 1024.0) else "$kbSize KB"
                val caption = "📄 <b>DOCUMENT</b>  ·  <i>${CardFormatter.esc(appName)}</i>\n$senderHtml\n<code>${CardFormatter.esc(acquired.displayName.take(80))}</code>  <i>($sizeLabel)</i>\n\n${CardFormatter.minimalFooter(telemetry)}"
                val res = api.sendDocument(config.botToken, config.chatId, acquired.file, caption, muteKb, acquired.displayName)
                if (res.code == 200) {
                    val mid = TelegramApi.extractMessageId(res.body)
                    if (replyAction != null && mid > 0L) {
                        ReplyRegistry.register(mid, ReplyTarget(pkg, appName, senderLabel, replyAction))
                    }
                    db.recordStat("sent_live", appName)
                    db.addLog("OK", "Doc", "$senderLabel (${acquired.displayName})")
                    return
                } else {
                    db.addLog("ERR", "Doc", "Upload HTTP ${res.code}: ${res.body.take(80)}")
                }
            } finally {
                if (acquired.isTempCache) runCatching { acquired.file.delete() }
            }
        }

        val note = when {
            !hasVoiceStoragePermission() -> "📄 Document (grant Voice/Media Files Access on Home tab to forward PDFs)"
            else -> "${rawBody.ifBlank { "📄 Document" }} (enable WhatsApp Documents Auto-Download so file saves to phone)"
        }
        val msg = "📄 <b>DOCUMENT</b>  ·  <i>${CardFormatter.esc(appName)}</i>\n$senderHtml\n\n<blockquote>${CardFormatter.esc(note)}</blockquote>\n\n${CardFormatter.minimalFooter(telemetry)}"
        val (code, mid) = deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = isQuiet() && !isVip, replyMarkup = muteKb))
        if (code == 200) {
            if (replyAction != null && mid > 0L) ReplyRegistry.register(mid, ReplyTarget(pkg, appName, senderLabel, replyAction))
            db.recordStat("sent_live", appName)
            db.addLog("WARN", "Doc", "Fallback card ($senderLabel — file not found)")
        }
    }

    // --- WhatsApp Playable Voice Forwarding to Telegram + Optional AI Transcript ---
    private fun hasVoiceStoragePermission(): Boolean = if (Build.VERSION.SDK_INT >= 30) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    private suspend fun handleWhatsAppVoiceNote(
        pkg: String,
        appName: String,
        cls: ClassificationResult,
        resolved: ResolvedCaller?,
        senderLabel: String,
        replyAction: PendingReplyAction?,
        mediaHint: NotificationMediaHint? = null
    ) {
        val telemetry = getTelemetry()
        val senderHtml = CardFormatter.formatNotifSenderHtml(senderLabel, "SOCIAL", resolved)
        val durBadge = if (cls.voiceDuration.isNotBlank()) "  <code>${CardFormatter.esc(cls.voiceDuration)}</code>" else ""
        val acquired = acquireWhatsAppMedia("audio", mediaHint) {
            ContactsHelper.findLatestWhatsAppOpus(300L) { db.isVoiceSeen(it) }
        }
        val audioFile = acquired?.file

        try {
            var transcript = ""
            var engineName = ""
            if (audioFile != null) {
                if (config.groqApiKey.isNotBlank()) {
                    val (t, _) = api.transcribeGroq(audioFile, config.groqApiKey)
                    if (t.isNotBlank()) { transcript = t; engineName = "Groq Whisper" }
                }
                if (transcript.isBlank() && config.geminiApiKey.isNotBlank()) {
                    val (t, _) = api.transcribeGemini(audioFile, config.geminiApiKey, config.geminiModel, config.voiceStyle)
                    if (t.isNotBlank()) { transcript = t; engineName = "Gemini Flash" }
                }
            }

            // Audio-First: forward playable WhatsApp voice note directly into Telegram so user can tap Play & listen!
            if (audioFile != null && config.voiceSendAudio) {
                val caption = buildString {
                    append("🎤 <b>VOICE NOTE</b>  ·  <i>${CardFormatter.esc(appName)}</i>$durBadge\n$senderHtml")
                    if (transcript.isNotBlank() && transcript.length <= 580) {
                        val bodyHtml = transcript.lines().joinToString("\n") { line ->
                            val enMatch = Regex("^EN:\\s*(.+)$").find(line)
                            if (enMatch != null) "<i>🇬🇧 ${CardFormatter.esc(enMatch.groupValues[1])}</i>" else CardFormatter.esc(line)
                        }
                        append("\n\n<blockquote>$bodyHtml</blockquote>")
                        append("\n\n<i>${CardFormatter.esc(telemetry.deviceName)}  ·  ${CardFormatter.esc(engineName)}</i>")
                    } else {
                        append("\n\n${CardFormatter.minimalFooter(telemetry)}")
                    }
                }
                val vRes = api.sendVoice(config.botToken, config.chatId, audioFile, caption)
                if (vRes.code == 200) {
                    val vMid = TelegramApi.extractMessageId(vRes.body)
                    if (replyAction != null && vMid > 0L) {
                        ReplyRegistry.register(vMid, ReplyTarget(pkg, appName, senderLabel, replyAction))
                    }
                    db.recordStat("sent_live", appName)
                    db.addLog("OK", "Voice", "$senderLabel (playable audio${if (engineName.isNotBlank()) " + $engineName" else ""})")
                    // If transcript was too long for caption, send full card right below
                    if (transcript.length > 580) {
                        val card = CardFormatter.formatVoiceCard(appName, senderHtml, cls.voiceDuration, transcript, engineName, telemetry)
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, card, silent = true))
                    }
                    return
                } else {
                    db.addLog("ERR", "Voice", "Upload HTTP ${vRes.code}: ${vRes.body.take(80)}")
                }
            }

            // Fallback text card (if storage perm missing, WhatsApp auto-download off, or audio upload disabled/failed)
            val msg = if (transcript.isNotBlank()) {
                CardFormatter.formatVoiceCard(appName, senderHtml, cls.voiceDuration, transcript, engineName, telemetry)
            } else {
                val hint = when {
                    !hasVoiceStoragePermission() -> "🎤 Voice message (grant Voice/Media Files Access on Home tab to listen directly in Telegram)"
                    audioFile == null -> "🎤 Voice message (audio file not downloaded yet — enable WhatsApp auto-download)"
                    else -> "🎤 Voice message (upload failed — check Logs tab)"
                }
                "🎤 <b>VOICE NOTE</b>  ·  <i>${CardFormatter.esc(appName)}</i>$durBadge\n$senderHtml\n\n<blockquote><i>${CardFormatter.esc(hint)}</i></blockquote>\n\n${CardFormatter.minimalFooter(telemetry)}"
            }

            val (code, mid) = deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false))
            if (code == 200) {
                if (replyAction != null && mid > 0L) {
                    ReplyRegistry.register(mid, ReplyTarget(pkg, appName, senderLabel, replyAction))
                }
                db.recordStat("sent_live", appName)
                db.addLog("WARN", "Voice", "$senderLabel (${engineName.ifBlank { "fallback card" }})")
            }
        } finally {
            if (acquired != null && acquired.isTempCache) {
                runCatching { acquired.file.delete() }
            }
        }
    }

    // --- VoIP Calls ---
    private suspend fun handleVoipStart(pkg: String, appName: String, title: String, tb: String) {
        val rawWho = NotificationClassifier.stripMsgCount(title).ifBlank { "Caller" }
        val chash = md5("voip:$pkg:$rawWho")
        val existing = activeVoipCalls[chash]
        if (existing != null && (System.currentTimeMillis() - existing.startMs) < 7_200_000L) return

        val caller = if (CardFormatter.isPhoneLike(rawWho)) resolveCallerLocal("", rawWho) else ResolvedCaller(rawWho)
        val ctype = if (tb.contains("video call", true)) "Video Call" else "Voice Call"
        val t12 = time12()
        val state = ActiveCallState(System.currentTimeMillis(), t12, ctype, caller)
        activeVoipCalls[chash] = state

        val msg = "📞 <b>LIVE CALL</b>  ·  <i>${CardFormatter.esc(appName)} · $ctype</i>\n${CardFormatter.formatCallerHtml(caller)}\n\n<blockquote>⏱ <b>Live</b>  ·  Started at $t12</blockquote>\n\n${CardFormatter.minimalFooter(getTelemetry())}"
        val (code, mid) = deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false))
        if (code == 200) {
            state.messageId = mid
            db.recordStat("call_event", appName)
            db.addLog("OK", "VoIP", "Live: ${caller.displayName}")
        }
    }

    fun handleVoipEnded(pkg: String, appName: String, title: String) {
        if (pkg !in voipPkgs) return
        scope.launch {
            val rawWho = NotificationClassifier.stripMsgCount(title).ifBlank { "Caller" }
            val chash = md5("voip:$pkg:$rawWho")
            val state = activeVoipCalls.remove(chash) ?: return@launch
            val durSec = (System.currentTimeMillis() - state.startMs) / 1000L
            val durTxt = CardFormatter.formatDuration(durSec)
            val msg = "✅ <b>CALL ENDED</b>  ·  <i>${CardFormatter.esc(appName)} · ${state.callType}</i>\n${CardFormatter.formatCallerHtml(state.caller)}\n\n<blockquote>⏱ <b>$durTxt</b>  ·  <i>${state.startTime12} → ${time12()}</i></blockquote>\n\n${CardFormatter.minimalFooter(getTelemetry())}"
            if (state.messageId > 0L) {
                val res = api.postTelegram(config.botToken, "editMessageText", CardFormatter.buildSendPayload(config.chatId, msg, editMessageId = state.messageId).toString())
                if (res.code != 200) deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false))
            } else {
                deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false))
            }
        }
    }

    // --- 2. SIM Calls (with CallLog Fallback + Instant Delivery + Async Truecaller Edit!) ---
    private suspend fun resolveSimNumberWithFallback(initialNumber: String?, waitForCallLog: Boolean): Pair<String, String> {
        val direct = CardFormatter.stripBidi(initialNumber.orEmpty())
        if (direct.isNotBlank() && direct.any { it.isDigit() }) {
            return "" to direct
        }
        val hint = recentDialerHint()
        if (!hint.isNullOrBlank()) {
            return "" to hint
        }
        if (waitForCallLog) {
            // Android Telecom writes CallLog shortly after IDLE; check immediately then retry once
            var rec = ContactsHelper.lookupRecentCallLog(context, 35L)
            if (rec == null) {
                delay(750L)
                rec = ContactsHelper.lookupRecentCallLog(context, 40L)
            }
            if (rec != null && rec.number.isNotBlank()) {
                return rec.cachedName to rec.number
            }
        }
        return "" to ""
    }

    fun handleSimCallActive(number: String?) {
        if (!config.forwardingEnabled || !config.isConfigured()) return
        scope.launch {
            if (number.isNullOrBlank() && recentDialerHint().isNullOrBlank()) {
                delay(350L)
            }
            val (cachedName, resolvedNum) = resolveSimNumberWithFallback(number, waitForCallLog = false)
            val caller = resolveCallerLocal(cachedName, resolvedNum)
            val t12 = time12()
            val simTag = ContactsHelper.getActiveSimBadge(context)
            val state = ActiveCallState(System.currentTimeMillis(), t12, "Voice Call", caller)
            activeGsmCall = state
            val msg = "📞 <b>LIVE CALL</b>  ·  <i>Phone</i>\n${CardFormatter.formatCallerHtml(caller)}\n\n<blockquote>⏱ <b>Live</b>  ·  Started at $t12</blockquote>\n\n${CardFormatter.minimalFooter(getTelemetry(), simTag)}"
            val (code, mid) = deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false))
            if (code == 200) {
                state.messageId = mid
                db.recordStat("call_event", "Phone")
                db.addLog("OK", "Call", "Active: ${caller.displayName}")
            }
        }
    }

    fun updateActiveSimCallNumber(number: String) {
        val clean = CardFormatter.stripBidi(number)
        if (clean.isBlank()) return
        scope.launch {
            val state = activeGsmCall ?: return@launch
            if (state.caller.rawNumber.isNotBlank()) return@launch
            val resolved = resolveCallerLocal("", clean)
            state.caller = resolved
            if (state.messageId > 0L) {
                val simTag = ContactsHelper.getActiveSimBadge(context)
                val msg = "📞 <b>LIVE CALL</b>  ·  <i>Phone</i>\n${CardFormatter.formatCallerHtml(resolved)}\n\n<blockquote>⏱ <b>Live</b>  ·  Started at ${state.startTime12}</blockquote>\n\n${CardFormatter.minimalFooter(getTelemetry(), simTag)}"
                api.postTelegram(
                    config.botToken,
                    "editMessageText",
                    CardFormatter.buildSendPayload(config.chatId, msg, editMessageId = state.messageId).toString()
                )
            }
        }
    }

    fun handleSimCallEnded(number: String?) {
        val state = activeGsmCall ?: return
        activeGsmCall = null
        scope.launch {
            val caller = if (state.caller.rawNumber.isBlank()) {
                val (cachedName, resolvedNum) = resolveSimNumberWithFallback(number, waitForCallLog = true)
                if (resolvedNum.isNotBlank()) resolveCallerLocal(cachedName, resolvedNum) else state.caller
            } else state.caller
            val durSec = (System.currentTimeMillis() - state.startMs) / 1000L
            val durTxt = CardFormatter.formatDuration(durSec)
            val simTag = ContactsHelper.getActiveSimBadge(context)
            val msg = "✅ <b>CALL ENDED</b>  ·  <i>Phone · Voice Call</i>\n${CardFormatter.formatCallerHtml(caller)}\n\n<blockquote>⏱ <b>$durTxt</b>  ·  <i>${state.startTime12} → ${time12()}</i></blockquote>\n\n${CardFormatter.minimalFooter(getTelemetry(), simTag)}"
            if (state.messageId > 0L) {
                val res = api.postTelegram(config.botToken, "editMessageText", CardFormatter.buildSendPayload(config.chatId, msg, editMessageId = state.messageId).toString())
                if (res.code != 200) deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false))
            } else {
                deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false))
            }
        }
    }

    fun handleSimCallMissed(number: String?) {
        activeGsmCall = null
        if (!config.forwardingEnabled || !config.isConfigured()) return
        scope.launch {
            val (cachedName, resolvedNum) = resolveSimNumberWithFallback(number, waitForCallLog = true)
            val caller = resolveCallerLocal(cachedName, resolvedNum)
            lastSimMissedMs = System.currentTimeMillis()
            lastSimMissedDigits = caller.rawNumber.filter { it.isDigit() }
            val t12 = time12()
            val telemetry = getTelemetry()
            val simTag = ContactsHelper.getActiveSimBadge(context)
            val markup = CardFormatter.missedCallMarkup(caller.rawNumber.ifBlank { caller.displayName })
            val msg = "📵 <b>MISSED CALL</b>  ·  <i>Phone</i>\n${CardFormatter.formatCallerHtml(caller)}\n\n<blockquote>Missed at <b>$t12</b></blockquote>\n\n${CardFormatter.minimalFooter(telemetry, simTag)}"
            val (code, mid) = deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false, replyMarkup = markup))
            if (code == 200) {
                db.recordStat("call_event", "Phone")
                db.addLog("OK", "MissedCall", caller.displayName)
            }

            // Non-blocking Async Truecaller Enrichment -> edits card in-place!
            if (code == 200 && mid > 0L && caller.source == CallerSource.NONE && config.tcToken.isNotBlank()) {
                val digits = caller.rawNumber.filter { it.isDigit() }
                if (digits.length in 7..15 && db.getTcCache(digits) == null) {
                    val tc = api.queryTruecaller(digits, config.tcToken, config.tcCountry)
                    if (tc.httpCode in setOf(401, 403, 429)) {
                        config.tcLastErrorCode = tc.httpCode
                    } else if (tc.httpCode == 200) {
                        config.tcLastErrorCode = 0
                        db.putTcCache(digits, tc.name.ifBlank { "NOTFOUND" }, tc.carrier, tc.spamScore)
                        if (tc.name.isNotBlank()) {
                            val enriched = ResolvedCaller(tc.name, caller.rawNumber, CallerSource.TRUECALLER, tc.carrier, tc.spamScore)
                            val editMsg = "📵 <b>MISSED CALL</b>  ·  <i>Phone</i>\n${CardFormatter.formatCallerHtml(enriched)}\n\n<blockquote>Missed at <b>$t12</b></blockquote>\n\n${CardFormatter.minimalFooter(telemetry, simTag)}"
                            api.postTelegram(
                                config.botToken,
                                "editMessageText",
                                CardFormatter.buildSendPayload(config.chatId, editMsg, replyMarkup = markup, editMessageId = mid).toString()
                            )
                            db.addLog("OK", "Truecaller", "Enriched mid=$mid: ${tc.name}")
                        }
                    }
                }
            }
        }
    }

    // --- 3. Charging Telemetry, Charge Speed, >=90% Complete, Overheat Alarm & Low-Battery SOS ---
    fun handlePowerConnected() {
        if (!config.forwardingEnabled || !config.isConfigured()) return
        scope.launch {
            val t = getTelemetry()
            config.chargeStartTs = System.currentTimeMillis() / 1000L
            config.chargeStartPct = t.batteryPct
            config.chargeStartTemp = t.tempC
            config.chargeFullNotified = t.batteryPct >= 90
            val msg = "⚡ <b>CHARGING STARTED</b>\n\n<blockquote>🔋 Level: <b>${t.batteryPct}%</b>\n🔌 Source: <b>${CardFormatter.esc(t.powerSource)}</b>\n🌡️ Temp: <code>${CardFormatter.esc(t.tempC)}</code></blockquote>\n\n${CardFormatter.minimalFooter(t)}"
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = isQuiet()))
            db.addLog("OK", "Power", "Connected at ${t.batteryPct}%")
        }
    }

    fun handlePowerDisconnected() {
        if (!config.forwardingEnabled || !config.isConfigured()) return
        scope.launch {
            val t = getTelemetry()
            val nowSec = System.currentTimeMillis() / 1000L
            val startTs = config.chargeStartTs
            val startPct = config.chargeStartPct
            val startTemp = config.chargeStartTemp
            config.chargeStartTs = 0L
            config.chargeStartPct = -1
            config.chargeFullNotified = false

            val elapsedSec = if (startTs > 0L) (nowSec - startTs).coerceAtLeast(1L) else 0L
            val durStr = if (elapsedSec > 0L) CardFormatter.formatDuration(elapsedSec) else "Unknown"
            val diff = if (startPct >= 0 && t.batteryPct >= 0) t.batteryPct - startPct else 0
            val deltaLine = if (startPct >= 0 && t.batteryPct >= 0) {
                val sign = if (diff >= 0) "+$diff%" else "$diff%"
                "🔋 Level: <b>${t.batteryPct}%</b>  (<i>$startPct% → ${t.batteryPct}%</i>, <b>$sign</b>)"
            } else "🔋 Level: <b>${t.batteryPct}%</b>"
            // #5 Charge speed stats (%/hr) when charged >= 3 min
            val speedLine = if (elapsedSec >= 180L && diff > 0) {
                val pctPerHr = (diff * 3600.0 / elapsedSec).toInt().coerceAtLeast(1)
                "\n⚡ Speed: <b>~${pctPerHr}%/hr</b>"
            } else ""
            val tempLine = if (startTemp.isNotBlank() && startTemp != "N/A" && t.tempC != "N/A" && startTemp != t.tempC) {
                "🌡️ Temp: <b>${CardFormatter.esc(t.tempC)}</b>  (<i>${CardFormatter.esc(startTemp)} → ${CardFormatter.esc(t.tempC)}</i>)"
            } else "🌡️ Temp: <b>${CardFormatter.esc(t.tempC)}</b>"
            val lowNote = if (t.batteryPct in 0..20) "\n⚠️ <b>Low Battery:</b> ${t.batteryPct}% remaining while unplugged!" else ""

            val msg = "🔌 <b>UNPLUGGED</b>  ·  <i>Charge Summary</i>\n\n<blockquote>$deltaLine\n⏱ Duration: <b>$durStr</b>$speedLine\n$tempLine$lowNote</blockquote>\n\n${CardFormatter.minimalFooter(t)}"
            val silent = isQuiet() && t.batteryPct > 20
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = silent))
            db.addLog("OK", "Power", "Unplugged at ${t.batteryPct}% ($durStr)")
        }
    }

    fun checkBatteryMilestones(pct: Int, isCharging: Boolean, tempTenths: Int = -1) {
        if (!config.forwardingEnabled || !config.isConfigured()) return

        val nowSec = System.currentTimeMillis() / 1000L

        // #5 Battery Overheat Protection Alarm (>= 43C while charging, or >= 45C anytime)
        if (config.overheatAlertEnabled && tempTenths > 0) {
            val tempC = tempTenths / 10.0
            val threshold = config.overheatThresholdC.toDouble()
            val triggerHeat = (isCharging && tempC >= threshold) || tempC >= (threshold + 2.0)
            if (triggerHeat && (nowSec - config.lastOverheatTs) >= 1800L) {
                config.lastOverheatTs = nowSec
                scope.launch {
                    val t = getTelemetry()
                    val tempStr = String.format(Locale.US, "%.1f°C", tempC)
                    val msg = "🔥 <b>BATTERY OVERHEAT</b>  ·  <i>${CardFormatter.esc(t.deviceName)}</i>\n\n<blockquote>🌡️ Temp: <b>$tempStr</b> (Limit: ${config.overheatThresholdC}°C)\n🔋 Level: <b>$pct%</b> (${CardFormatter.esc(t.powerSource)})\nUnplug charger or let the phone cool down.</blockquote>\n\n${CardFormatter.minimalFooter(t)}"
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false))
                    db.addLog("WARN", "Heat", "Overheat alarm sent ($tempStr)")
                }
            }
        }

        // >= 90% Battery Health Unplug Alert (inspired by Satelite_Whatsapp_Hub_v3)
        if (isCharging && pct >= 90 && config.chargeFullAlertEnabled && !config.chargeFullNotified) {
            config.chargeFullNotified = true
            scope.launch {
                val t = getTelemetry()
                val msg = "🔋 <b>CHARGED TO ${pct}%</b>  ·  <i>Ready to Unplug</i>\n\n<blockquote>Battery reached <b>$pct%</b> (${CardFormatter.esc(t.tempC)}).\nUnplug charger to preserve battery health.</blockquote>\n\n${CardFormatter.minimalFooter(t)}"
                deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = isQuiet()))
                db.addLog("OK", "Power", "90% charge alert sent ($pct%)")
            }
        } else if (!isCharging && pct < 85 && config.chargeFullNotified) {
            config.chargeFullNotified = false
        }

        // <= 20% Low-Battery SOS
        if (isCharging || pct > 20) {
            if (pct > 25) config.lastSosTs = 0L
            return
        }
        if (nowSec - config.lastSosTs < 3600L) return
        config.lastSosTs = nowSec
        scope.launch {
            val t = getTelemetry()
            val msg = "🪫 <b>LOW BATTERY SOS</b>  ·  <i>${CardFormatter.esc(t.deviceName)}</i>\n\n<blockquote>Battery dropped to <b>$pct%</b> while unplugged.\nPlug in charger soon so OTPs &amp; calls stay online.</blockquote>\n\n${CardFormatter.minimalFooter(t)}"
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false))
            db.addLog("WARN", "SOS", "Low battery SOS sent ($pct%)")
        }
    }

    // Doze-safe catch-up scheduler (called by both AllioythCoreService and 15m WorkManager watchdog)
    fun runScheduledChecksCatchup() {
        if (!config.forwardingEnabled || !config.isConfigured()) return
        val cal = Calendar.getInstance()
        val h = cal.get(Calendar.HOUR_OF_DAY)
        val m = cal.get(Calendar.MINUTE)
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

        // Daily Audit catch-up window: 23:30 .. 23:59
        if (h == 23 && m >= 30 && config.lastAuditDay != day) {
            config.lastAuditDay = day
            sendDailyAudit()
        }
        // Health Heartbeat catch-up windows: 09:00..10:59 and 21:00..22:59
        val healthWindow = when (h) {
            in 9..10 -> 9
            in 21..22 -> 21
            else -> -1
        }
        if (healthWindow > 0) {
            val slot = "$day-$healthWindow"
            if (config.lastHealthSlot != slot) {
                config.lastHealthSlot = slot
                sendHealthReport(manual = false)
            }
        }
    }

    // --- 4. Daily Audit (HTTP-200 Safe Clear!) & Health Report ---
    fun sendDailyAudit() {
        if (!config.isConfigured()) return
        scope.launch {
            val s = db.getTodayStats()
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val report = "FORWARDED=${s.forwarded} (Merged: ${s.merged}, Calls: ${s.calls}, Queued: ${s.queued})\nBLOCKED=${s.blocked}\nTOP_BLK=${s.topBlocked}"
            val msg = "📊 <b>DAILY AUDIT</b>  ·  <i>$day</i>\n\n<blockquote>${CardFormatter.esc(report)}</blockquote>\n\n${CardFormatter.minimalFooter(getTelemetry())}"
            val (code, _) = deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = isQuiet()))
            if (code == 200) {
                db.clearStats()
                db.addLog("OK", "Audit", "Daily audit sent & stats reset")
            }
        }
    }

    fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        return flat.contains(context.packageName)
    }

    fun isBatteryWhitelistEnabled(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun sendHealthReport(manual: Boolean = false) {
        if (!config.isConfigured()) return
        scope.launch {
            val nlOk = isNotificationListenerEnabled()
            val dozeOk = isBatteryWhitelistEnabled()
            val contactsOk = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
            val mediaOk = hasVoiceStoragePermission()
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val ramStr = "${mi.availMem / (1024 * 1024)}/${mi.totalMem / (1024 * 1024)} MB free"
            val q = db.queueCount()
            val dl = db.deadLetterCount()
            val tcCnt = db.tcCacheValidCount()

            val tcWarn = when (config.tcLastErrorCode) {
                401, 403 -> "\n⚠️ Truecaller: <b>Token Expired (HTTP ${config.tcLastErrorCode})</b>"
                429 -> "\n⚠️ Truecaller: <b>Rate Limited (HTTP 429)</b>"
                else -> ""
            }
            val alarm = !nlOk || config.tcLastErrorCode in setOf(401, 403)
            val hdr = if (alarm) "🚨 <b>HEALTH ALARM</b>  ·  <i>Action Needed</i>" else "✅ <b>SYSTEM OK</b>  ·  <i>Native APK v1.3.1</i>"
            val silent = !manual && !alarm
            val kb = if (alarm) CardFormatter.healthRetryMarkup() else null

            val msg = "$hdr\n\n<blockquote>🔔 Notif Access: <b>${if (nlOk) "✅ Bound" else "❌ Disabled"}</b>\n📇 Contacts Perm: <b>${if (contactsOk) "✅ Granted" else "⚠️ Missing"}</b>\n📂 Media Access: <b>${if (mediaOk) "✅ Granted" else "⚠️ Missing"}</b>\n🔋 Battery Exempt: <b>${if (dozeOk) "✅ Exempt" else "⚠️ Optimized"}</b>$tcWarn\n🔎 TC Cache: <code>$tcCnt</code>  ·  📦 Queue: <code>$q</code>  ·  ☠️ Dead: <code>$dl</code>\n🧠 RAM: <code>$ramStr</code></blockquote>\n\n${CardFormatter.minimalFooter(getTelemetry())}"
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = silent, replyMarkup = kb))
        }
    }

    // --- 5. Offline Queue Flush (4xx Dead-Letter Safe) ---
    fun flushQueue(onDone: ((Int, Int) -> Unit)? = null) {
        if (!config.isConfigured()) { onDone?.invoke(0, 0); return }
        scope.launch {
            var sent = 0
            var dead = 0
            repeat(25) {
                val item = db.peekQueue() ?: return@repeat
                val res = api.postTelegram(config.botToken, item.method, item.payloadJson)
                when {
                    res.code == 200 -> {
                        db.deleteQueueItem(item.id)
                        sent++
                    }
                    res.code in 400..499 && res.code != 429 -> {
                        db.deadLetterItem(item, res.code)
                        dead++
                    }
                    else -> return@repeat // Transient 0/429/5xx -> stop & retry later
                }
            }
            if (sent > 0 || dead > 0) {
                db.addLog("OK", "Queue", "Flushed $sent sent, $dead dead-lettered")
            }
            onDone?.invoke(sent, dead)
        }
    }

    // --- 6. On-Demand Number Lookup (Contacts + Truecaller) ---
    fun lookupNumberSync(rawNumber: String): String {
        val clean = rawNumber.trim()
        val digits = clean.filter { it.isDigit() }
        if (digits.length !in 7..15) return "Usage: <code>/lookup &lt;phone_number&gt;</code> (7–15 digits)"

        val contact = ContactsHelper.lookupContactName(context, clean)
        if (!contact.isNullOrBlank()) {
            return "📇 <b>Number Lookup</b>\n📞 <code>${CardFormatter.esc(clean)}</code>\n👤 <b>${CardFormatter.esc(contact)}</b>\n📂 <i>Source: Android Contacts</i>"
        }

        val cached = db.getTcCache(digits)
        if (cached != null && cached.name != "NOTFOUND") {
            return formatTcLookupReply(clean, cached.name, cached.carrier, cached.spamScore, "Truecaller (cached)")
        }

        if (config.tcToken.isNotBlank() && cached == null) {
            val tc = api.queryTruecaller(digits, config.tcToken, config.tcCountry)
            if (tc.httpCode in setOf(401, 403, 429)) {
                config.tcLastErrorCode = tc.httpCode
                return "📇 <b>Number Lookup</b>\n📞 <code>${CardFormatter.esc(clean)}</code>\n⚠️ Truecaller error (HTTP ${tc.httpCode})"
            }
            if (tc.httpCode == 200) {
                config.tcLastErrorCode = 0
                db.putTcCache(digits, tc.name.ifBlank { "NOTFOUND" }, tc.carrier, tc.spamScore)
                if (tc.name.isNotBlank()) {
                    return formatTcLookupReply(clean, tc.name, tc.carrier, tc.spamScore, "Truecaller (live)")
                }
            }
        }
        val hint = if (config.tcToken.isBlank()) "\n💡 <i>Add TC_Token in Settings for Truecaller fallback.</i>" else ""
        return "📇 <b>Number Lookup</b>\n📞 <code>${CardFormatter.esc(clean)}</code>\n❓ Not found in Contacts or Truecaller.$hint"
    }

    private fun formatTcLookupReply(raw: String, name: String, carrier: String, spam: Int, src: String): String {
        val extra = buildString {
            if (carrier.isNotBlank()) append("\n📡 Carrier: <code>${CardFormatter.esc(carrier)}</code>")
            if (spam > 0) append("\n⚠️ Spam Score: <code>$spam</code>")
        }
        return "🔍 <b>Truecaller Lookup</b>\n📞 <code>${CardFormatter.esc(raw)}</code>\n👤 <b>${CardFormatter.esc(name)}</b>$extra\n📂 <i>Source: $src</i>"
    }

    // --- 7. Built-in Telegram Bot Commands & 2-Way Reply ---
    fun handleTelegramReplyToMessage(replyToMsgId: Long, replyText: String) {
        scope.launch {
            val target = ReplyRegistry.getByTelegramMessageId(replyToMsgId)
            if (target == null) {
                deliverOrQueue(
                    CardFormatter.buildSendPayload(
                        config.chatId,
                        "⚠️ Reply session expired for that message (or app doesn't support quick reply). Use <code>/reply &lt;text&gt;</code> for the latest chat."
                    )
                )
                return@launch
            }
            val ok = ReplyRegistry.sendReply(context, target.action, replyText)
            if (ok) {
                db.addLog("OK", "Reply", "Replied to ${target.senderLabel} (${target.appName})")
                deliverOrQueue(
                    CardFormatter.buildSendPayload(
                        config.chatId,
                        "↩️ <b>Replied</b> to <b>${CardFormatter.esc(target.senderLabel)}</b>  ·  <i>${CardFormatter.esc(target.appName)}</i>\n<blockquote>${CardFormatter.esc(replyText.take(300))}</blockquote>"
                    )
                )
            } else {
                db.addLog("ERR", "Reply", "Failed replying to ${target.senderLabel}")
                deliverOrQueue(
                    CardFormatter.buildSendPayload(
                        config.chatId,
                        "⚠️ Could not deliver reply to <b>${CardFormatter.esc(target.senderLabel)}</b> (notification may have been dismissed)."
                    )
                )
            }
        }
    }

    // #4 Voice-to-Text Swipe Reply from Telegram -> WhatsApp/SMS
    fun handleTelegramVoiceReply(replyToMsgId: Long, voiceFileId: String) {
        scope.launch {
            val target = ReplyRegistry.getByTelegramMessageId(replyToMsgId) ?: ReplyRegistry.latestTarget
            if (target == null) {
                deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ No active reply session for that message."))
                return@launch
            }
            if (config.groqApiKey.isBlank() && config.geminiApiKey.isBlank()) {
                deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Add a <b>Groq</b> or <b>Gemini</b> API key in Allioyth Settings to use Voice-to-Text swipe replies."))
                return@launch
            }
            val tmpFile = File(context.cacheDir, "tg_reply_${System.currentTimeMillis()}.ogg")
            try {
                val downloaded = api.downloadTelegramFile(config.botToken, voiceFileId, tmpFile)
                if (!downloaded) {
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Failed downloading your Telegram voice note."))
                    return@launch
                }
                var transcript = ""
                if (config.groqApiKey.isNotBlank()) {
                    val (t, _) = api.transcribeGroq(tmpFile, config.groqApiKey)
                    if (t.isNotBlank()) transcript = t
                }
                if (transcript.isBlank() && config.geminiApiKey.isNotBlank()) {
                    val (t, _) = api.transcribeGemini(tmpFile, config.geminiApiKey, config.geminiModel, "original")
                    if (t.isNotBlank()) transcript = t
                }
                if (transcript.isBlank()) {
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Could not transcribe your voice note — check Groq/Gemini API key."))
                    return@launch
                }
                val ok = ReplyRegistry.sendReply(context, target.action, transcript)
                if (ok) {
                    db.addLog("OK", "VoiceReply", "Replied to ${target.senderLabel}")
                    deliverOrQueue(
                        CardFormatter.buildSendPayload(
                            config.chatId,
                            "🎤↩️ <b>Voice-Replied</b> to <b>${CardFormatter.esc(target.senderLabel)}</b>  ·  <i>${CardFormatter.esc(target.appName)}</i>\n<blockquote>${CardFormatter.esc(transcript.take(350))}</blockquote>"
                        )
                    )
                } else {
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Transcribed but could not send to <b>${CardFormatter.esc(target.senderLabel)}</b> (notification dismissed)."))
                }
            } finally {
                runCatching { tmpFile.delete() }
            }
        }
    }

    fun handleBotCommand(rawCmd: String, arg: String, sourceMessageId: Long = 0L) {
        scope.launch {
            when (rawCmd.lowercase()) {
                "start", "help" -> {
                    val help = """
                        <b>📱 Allioyth v${CardFormatter.esc(com.allioyth.forward.BuildConfig.VERSION_NAME)} Command Hub</b>
                        • <code>/menu</code> — Control Panel
                        • <code>/status</code> — Battery, Temp, Speed, RAM &amp; Storage
                        • <code>/missed</code> — Last 5 Calls (with Google Contacts)
                        • <code>/sms &lt;num_or_name&gt; &lt;text&gt;</code> — Send Fresh SMS
                        • <code>/reply &lt;text&gt;</code> — Reply Latest <i>(or swipe-reply text/voice!)</i>
                        • <code>/away on &lt;msg&gt;</code> · <code>/away off</code> — Auto-Reply
                        • <code>/translate on|off</code> — Auto-Translate to English
                        • <code>/cleanup [days]</code> — Scan &amp; Clean Old WA Media
                        • <code>/update</code> · <code>/update now</code> — Check &amp; Install OTA Update
                        • <code>/health</code> · <code>/loc</code> · <code>/ring</code> · <code>/stopring</code> · <code>/lock</code>
                        • <code>/lookup &lt;num&gt;</code> · <code>/voice</code> · <code>/quiet on|off</code>
                        • <code>/mute &lt;name&gt;</code> · <code>/unmute &lt;name&gt;</code> · <code>/flush</code>
                    """.trimIndent()
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, help))
                }
                "menu" -> {
                    val kb = JSONObject().put("inline_keyboard", JSONArray().apply {
                        put(JSONArray().put(btn("🔋 Status", "status")).put(btn("📵 Calls", "missed")).put(btn("📍 Location", "loc")))
                        put(JSONArray().put(btn("🩺 Health", "health")).put(btn("🎤 Last Voice", "voice")).put(btn("🌙 Quiet", "quiet")))
                        put(JSONArray().put(btn("✈️ Away", "away")).put(btn("🌐 Translate", "translate")).put(btn("🧹 Cleanup", "cleanup")))
                        put(JSONArray().put(btn("🔊 Ring", "ring")).put(btn("🔇 Stop Ring", "stopring")).put(btn("🔒 Lock", "lock")))
                        put(JSONArray().put(btn("📦 Flush Queue", "flush")).put(btn("⬆️ Update", "update")))
                    })
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🎛 <b>Allioyth v${CardFormatter.esc(com.allioyth.forward.BuildConfig.VERSION_NAME)} Control Panel</b>  ·  <i>${CardFormatter.esc(config.deviceName)}</i>", replyMarkup = kb))
                }
                "ping" -> deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🏓 Pong! <b>Allioyth v${com.allioyth.forward.BuildConfig.VERSION_NAME}</b> alive (${time12()})."))
                "update", "version" -> handleUpdateCommand(arg)
                "status", "battery" -> {
                    val t = getTelemetry()
                    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                    val ram = "${mi.availMem / (1024 * 1024)}/${mi.totalMem / (1024 * 1024)} MB"
                    val st = ContactsHelper.getStorageSummary()
                    val storStr = String.format(Locale.US, "%.1f/%.1f GB", st.freeMb / 1024.0, st.totalMb / 1024.0)
                    val simTag = ContactsHelper.getActiveSimBadge(context)
                    val simLine = if (simTag.isNotBlank()) "\n📶 SIM: <code>${CardFormatter.esc(simTag)}</code>" else ""
                    val qh = if (config.quietHoursEnabled) "ON (${config.quietStartHour}–${config.quietEndHour})" else "OFF"
                    val flags = "🌙 Quiet: <code>$qh</code>  ·  ✈️ Away: <code>${if (config.awayModeEnabled) "ON" else "OFF"}</code>  ·  🌐 Tr: <code>${if (config.autoTranslateEnabled) "ON" else "OFF"}</code>"
                    val msg = "📱 <b>${CardFormatter.esc(t.deviceName)} Status</b>\n\n<blockquote>🔋 Battery: <b>${t.batteryPct}%</b> (${CardFormatter.esc(t.powerSource)})\n🌡️ Temp: <code>${CardFormatter.esc(t.tempC)}</code> (Limit ${config.overheatThresholdC}°C)$simLine\n🧠 RAM Free: <code>$ram</code>  ·  💾 Disk: <code>$storStr</code>\n$flags\n📦 Queue: <code>${db.queueCount()}</code>  ·  ☠️ Dead: <code>${db.deadLetterCount()}</code></blockquote>"
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg))
                }
                "sms" -> handleSendSmsCommand(arg)
                "away" -> {
                    val trimmed = arg.trim()
                    when {
                        trimmed.equals("off", true) -> {
                            config.awayModeEnabled = false
                            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "✈️ Away Auto-Reply: <b>OFF</b>"))
                        }
                        trimmed.startsWith("on", true) -> {
                            val custom = trimmed.removePrefix("on").removePrefix("ON").removePrefix("On").trim()
                            if (custom.isNotBlank()) config.awayMessage = custom
                            config.awayModeEnabled = true
                            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "✈️ Away Auto-Reply: <b>ON</b>\n<blockquote>${CardFormatter.esc(config.awayMessage)}</blockquote>"))
                        }
                        trimmed.isBlank() -> {
                            config.awayModeEnabled = !config.awayModeEnabled
                            val st = if (config.awayModeEnabled) "ON" else "OFF"
                            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "✈️ Away Auto-Reply: <b>$st</b>\n<blockquote>${CardFormatter.esc(config.awayMessage)}</blockquote>"))
                        }
                        else -> {
                            config.awayMessage = trimmed
                            config.awayModeEnabled = true
                            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "✈️ Away Auto-Reply: <b>ON</b>\n<blockquote>${CardFormatter.esc(config.awayMessage)}</blockquote>"))
                        }
                    }
                }
                "translate" -> {
                    val mode = arg.trim().lowercase()
                    config.autoTranslateEnabled = when (mode) {
                        "on", "1", "true" -> true
                        "off", "0", "false" -> false
                        else -> !config.autoTranslateEnabled
                    }
                    val warn = if (config.autoTranslateEnabled && config.geminiApiKey.isBlank()) "\n⚠️ Add a <b>Gemini API Key</b> in Settings for translation." else ""
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🌐 Auto-Translate: <b>${if (config.autoTranslateEnabled) "ON" else "OFF"}</b>$warn"))
                }
                "cleanup" -> handleStorageCleanupCommand(arg)
                "missed", "calls" -> sendRecentCallsCard()
                "health", "heal" -> sendHealthReport(manual = true)
                "lookup", "num", "number" -> {
                    val reply = lookupNumberSync(arg)
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, reply))
                }
                "loc", "location" -> sendLocationCard()
                "ring" -> {
                    startLoudRing()
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🔊 <b>Ringing loudly</b> on ${CardFormatter.esc(config.deviceName)}. Send <code>/stopring</code> to stop."))
                }
                "stopring" -> {
                    stopLoudRing()
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🔇 Ring stopped."))
                }
                "lock" -> {
                    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                    val admin = ComponentName(context, AllioythDeviceAdmin::class.java)
                    if (dpm.isAdminActive(admin)) {
                        dpm.lockNow()
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🔒 Screen locked on <b>${CardFormatter.esc(config.deviceName)}</b>."))
                    } else {
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Enable <b>Remote Lock (Device Admin)</b> inside Allioyth Dashboard first."))
                    }
                }
                "quiet" -> {
                    val mode = arg.trim().lowercase()
                    config.quietHoursEnabled = when (mode) {
                        "on", "1", "true" -> true
                        "off", "0", "false" -> false
                        else -> !config.quietHoursEnabled
                    }
                    val state = if (config.quietHoursEnabled) "ON (${config.quietStartHour}:00–${config.quietEndHour}:00)" else "OFF"
                    deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🌙 Smart Quiet Hours: <b>$state</b>"))
                }
                "mutecard" -> {
                    val target = arg.trim()
                    if (target.isNotBlank()) {
                        val parts = config.muteRegex.split("|").map { it.trim() }.filter { it.isNotBlank() }.toMutableSet()
                        parts.add(Regex.escape(target))
                        config.muteRegex = parts.joinToString("|")
                        db.addLog("OK", "Mute", "1-tap muted: $target")
                        if (sourceMessageId > 0L) {
                            val unmuteKb = CardFormatter.unmuteCardMarkup(target)
                            if (unmuteKb != null) {
                                val editKbPayload = JSONObject()
                                    .put("chat_id", config.chatId)
                                    .put("message_id", sourceMessageId)
                                    .put("reply_markup", unmuteKb)
                                api.postTelegram(config.botToken, "editMessageReplyMarkup", editKbPayload.toString())
                            }
                        }
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🔇 Muted: <code>${CardFormatter.esc(target)}</code>  <i>(tap Unmute or send /unmute)</i>", silent = true))
                    }
                }
                "mute" -> {
                    val target = arg.trim()
                    if (target.isBlank()) {
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "Usage: <code>/mute &lt;app or name&gt;</code>\nCurrent mute regex: <code>${CardFormatter.esc(config.muteRegex.ifBlank { "(none)" })}</code>"))
                    } else {
                        val parts = config.muteRegex.split("|").map { it.trim() }.filter { it.isNotBlank() }.toMutableSet()
                        parts.add(Regex.escape(target))
                        config.muteRegex = parts.joinToString("|")
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🔇 Muted: <code>${CardFormatter.esc(target)}</code>"))
                    }
                }
                "unmute" -> {
                    val target = arg.trim()
                    if (target.isBlank()) {
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "Usage: <code>/unmute &lt;app or name&gt;</code>"))
                    } else {
                        val escTarget = Regex.escape(target)
                        val parts = config.muteRegex.split("|").map { it.trim() }
                            .filter { it.isNotBlank() && !it.equals(target, true) && !it.equals(escTarget, true) }
                        config.muteRegex = parts.joinToString("|")
                        config.mutedPackages = config.mutedPackages.filterNot { it.contains(target, true) }.toSet()
                        if (sourceMessageId > 0L) {
                            val muteKb = CardFormatter.muteCardMarkup(target)
                            if (muteKb != null) {
                                val editKbPayload = JSONObject()
                                    .put("chat_id", config.chatId)
                                    .put("message_id", sourceMessageId)
                                    .put("reply_markup", muteKb)
                                api.postTelegram(config.botToken, "editMessageReplyMarkup", editKbPayload.toString())
                            }
                        }
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🔔 Unmuted: <code>${CardFormatter.esc(target)}</code>", silent = true))
                    }
                }
                "reply" -> {
                    val msgText = arg.trim()
                    val latest = ReplyRegistry.latestTarget
                    if (msgText.isBlank()) {
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "Usage: <code>/reply &lt;message&gt;</code> (or simply swipe-reply text/voice to any forwarded card!)."))
                    } else if (latest == null) {
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ No recent replyable WhatsApp/SMS/Messenger notification cached yet."))
                    } else {
                        val ok = ReplyRegistry.sendReply(context, latest.action, msgText)
                        val status = if (ok) "↩️ <b>Replied</b> to <b>${CardFormatter.esc(latest.senderLabel)}</b> (<i>${CardFormatter.esc(latest.appName)}</i>)" else "⚠️ Reply failed — notification may be dismissed."
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, status))
                    }
                }
                "voice" -> {
                    val directOpus = ContactsHelper.findLatestWhatsAppOpus(maxAgeSec = 0L)
                    val msOpus = if (directOpus == null) {
                        ContactsHelper.findLatestWhatsAppViaMediaStore(context, "audio", maxAgeSec = 86_400L * 30L)
                    } else null
                    val opus = directOpus ?: msOpus?.file
                    if (opus == null) {
                        val permNote = if (!hasVoiceStoragePermission()) "\n⚠️ Grant <b>Voice/Media Access</b> on the Allioyth Home tab first." else ""
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "🎤 No WhatsApp voice file found in storage.$permNote"))
                    } else {
                        try {
                            var txt = ""; var eng = ""
                            if (config.groqApiKey.isNotBlank()) {
                                val (t, _) = api.transcribeGroq(opus, config.groqApiKey)
                                if (t.isNotBlank()) { txt = t; eng = "Groq Whisper" }
                            }
                            if (txt.isBlank() && config.geminiApiKey.isNotBlank()) {
                                val (t, _) = api.transcribeGemini(opus, config.geminiApiKey, config.geminiModel, config.voiceStyle)
                                if (t.isNotBlank()) { txt = t; eng = "Gemini Flash" }
                            }
                            val caption = buildString {
                                append("🎤 <b>Latest WhatsApp Voice</b>")
                                if (txt.isNotBlank() && txt.length <= 580) {
                                    append("\n\n<blockquote>${CardFormatter.esc(txt)}</blockquote>")
                                    append("\n<i>${CardFormatter.esc(eng)}</i>")
                                }
                            }
                            val vRes = api.sendVoice(config.botToken, config.chatId, opus, caption)
                            if (vRes.code != 200) {
                                deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Failed uploading voice file (HTTP ${vRes.code})."))
                            } else if (txt.length > 580) {
                                val card = CardFormatter.formatVoiceCard("WhatsApp", "👤 <b>Latest Voice Note</b>", "", txt, eng, getTelemetry())
                                deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, card))
                            }
                        } finally {
                            if (msOpus != null) runCatching { msOpus.file.delete() }
                        }
                    }
                }
                "flush" -> flushQueue { s, d ->
                    scope.launch {
                        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "📦 Queue flush done: <b>$s</b> sent, <b>$d</b> dead-lettered."))
                    }
                }
            }
        }
    }

    // #2 Send Brand-New SMS from Telegram (/sms <number_or_contact> <text>)
    private fun handleSendSmsCommand(rawArg: String) {
        val trimmed = rawArg.trim()
        val sp = trimmed.indexOfFirst { it.isWhitespace() }
        if (sp <= 0) {
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "Usage: <code>/sms &lt;number or contact_name&gt; &lt;message&gt;</code>\nExample: <code>/sms 01712345678 On my way</code>"))
            return
        }
        val toRaw = trimmed.substring(0, sp).trim()
        val body = trimmed.substring(sp + 1).trim()
        if (body.isBlank()) {
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ SMS message text cannot be empty."))
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Grant <b>Contacts, Calls, SMS &amp; Location</b> permission on the Allioyth Home tab first."))
            return
        }
        var targetNum = ""
        var targetLabel = toRaw
        if (CardFormatter.isPhoneLike(toRaw) || toRaw.filter { it.isDigit() }.length >= 3 && toRaw.all { it.isDigit() || it == '+' }) {
            targetNum = toRaw
            val contact = ContactsHelper.lookupContactName(context, toRaw)
            if (!contact.isNullOrBlank()) targetLabel = "$contact ($toRaw)"
        } else {
            val found = ContactsHelper.lookupPhoneByName(context, toRaw)
            if (found != null) {
                targetLabel = "${found.first} (${found.second})"
                targetNum = found.second
            }
        }
        if (targetNum.isBlank()) {
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "❓ Contact <code>${CardFormatter.esc(toRaw)}</code> not found in Google Contacts. Try using the phone number directly."))
            return
        }
        val sentOk = runCatching {
            val smsManager = if (Build.VERSION.SDK_INT >= 31) {
                context.getSystemService(android.telephony.SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                android.telephony.SmsManager.getDefault()
            }
            val parts = smsManager.divideMessage(body)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(targetNum, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(targetNum, null, body, null, null)
            }
            true
        }.getOrDefault(false)

        if (sentOk) {
            db.addLog("OK", "SMS", "Sent to $targetLabel")
            deliverOrQueue(
                CardFormatter.buildSendPayload(
                    config.chatId,
                    "📤 <b>SMS SENT</b>  ·  <i>${CardFormatter.esc(config.deviceName)}</i>\n👤 <b>${CardFormatter.esc(targetLabel)}</b>\n\n<blockquote>${CardFormatter.esc(body.take(400))}</blockquote>"
                )
            )
        } else {
            db.addLog("ERR", "SMS", "Failed sending to $targetLabel")
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Failed to send SMS to <code>${CardFormatter.esc(targetNum)}</code>. Check SIM &amp; SEND_SMS permission."))
        }
    }

    // #21 Auto Storage Cleaner (/cleanup [days] or /cleanup confirm [days])
    private fun handleStorageCleanupCommand(rawArg: String) {
        val parts = rawArg.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val isConfirm = parts.firstOrNull()?.equals("confirm", true) == true
        val days = (if (isConfirm) parts.getOrNull(1) else parts.firstOrNull())?.toIntOrNull()?.coerceIn(1, 365) ?: 30
        val stBefore = ContactsHelper.getStorageSummary()
        val diskStr = String.format(Locale.US, "%.2f / %.1f GB free", stBefore.freeMb / 1024.0, stBefore.totalMb / 1024.0)

        if (isConfirm) {
            val rep = ContactsHelper.scanOrCleanOldWhatsAppMedia(days, executeDelete = true)
            // Also prune stale app cache files
            runCatching { context.cacheDir.listFiles()?.forEach { if (it.isFile && it.name.startsWith("tg_reply_")) it.delete() } }
            val freedMb = String.format(Locale.US, "%.2f MB", rep.totalBytes / (1024.0 * 1024.0))
            val stAfter = ContactsHelper.getStorageSummary()
            val afterStr = String.format(Locale.US, "%.2f / %.1f GB free", stAfter.freeMb / 1024.0, stAfter.totalMb / 1024.0)
            db.addLog("OK", "Cleanup", "Deleted ${rep.fileCount} old files ($freedMb)")
            val msg = "🧹 <b>CLEANUP COMPLETE</b>  ·  <i>${CardFormatter.esc(config.deviceName)}</i>\n\n<blockquote>🗑️ Deleted: <b>${rep.fileCount} files</b> (&gt; ${days}d old)\n✨ Freed: <b>$freedMb</b>\n💾 Storage Now: <code>$afterStr</code></blockquote>"
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg))
        } else {
            val rep = ContactsHelper.scanOrCleanOldWhatsAppMedia(days, executeDelete = false)
            val estMb = String.format(Locale.US, "%.2f MB", rep.totalBytes / (1024.0 * 1024.0))
            val kb = if (rep.fileCount > 0) CardFormatter.cleanupConfirmMarkup(days) else null
            val permNote = if (!hasVoiceStoragePermission()) "\n⚠️ Grant <b>Voice/Media Access</b> on Home tab to scan WhatsApp storage." else ""
            val msg = "💾 <b>STORAGE REPORT</b>  ·  <i>${CardFormatter.esc(config.deviceName)}</i>\n\n<blockquote>Disk: <code>$diskStr</code>\nOld WA Media (&gt; ${days}d): <b>${rep.fileCount} files</b> (<code>$estMb</code>)$permNote</blockquote>"
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, replyMarkup = kb))
        }
    }

    private fun btn(text: String, cb: String) = JSONObject().put("text", text).put("callback_data", cb)

    private fun sendRecentCallsCard() {
        val calls = ContactsHelper.lookupRecentCallsList(context, 5)
        if (calls.isEmpty()) {
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "📵 No recent calls found (check <b>Contacts, Calls &amp; Location</b> permission)."))
            return
        }
        val fmt = SimpleDateFormat("MMM d, h:mm a", Locale.US)
        val lines = calls.joinToString("\n") { rec ->
            val icon = when (rec.callType) {
                CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> "📵"
                CallLog.Calls.OUTGOING_TYPE -> "📤"
                else -> "📞"
            }
            val resolved = resolveCallerLocal(rec.cachedName, rec.number)
            val who = if (resolved.source == CallerSource.CONTACTS && resolved.rawNumber.isNotBlank()) {
                "<b>${CardFormatter.esc(resolved.displayName)}</b> <code>${CardFormatter.esc(resolved.rawNumber)}</code>"
            } else {
                "<code>${CardFormatter.esc(resolved.rawNumber.ifBlank { resolved.displayName })}</code>"
            }
            "$icon $who  <i>(${fmt.format(Date(rec.dateMs))})</i>"
        }
        val msg = "📞 <b>RECENT CALLS</b>  ·  <i>${CardFormatter.esc(config.deviceName)}</i>\n\n<blockquote>$lines</blockquote>\n\n${CardFormatter.minimalFooter(getTelemetry())}"
        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg))
    }

    private fun buildPlainRecentCallsText(): String {
        val calls = ContactsHelper.lookupRecentCallsList(context, 5)
        if (calls.isEmpty()) return "No recent calls available (check Call Log permission)."
        val fmt = SimpleDateFormat("h:mm a", Locale.US)
        return calls.joinToString("\n") { rec ->
            val tag = when (rec.callType) {
                CallLog.Calls.MISSED_TYPE -> "MISSED"
                CallLog.Calls.OUTGOING_TYPE -> "OUT"
                else -> "IN"
            }
            val resolved = resolveCallerLocal(rec.cachedName, rec.number)
            val who = if (resolved.source == CallerSource.CONTACTS && resolved.rawNumber.isNotBlank()) {
                "${resolved.displayName} (${resolved.rawNumber})"
            } else resolved.rawNumber.ifBlank { resolved.displayName }
            "[$tag] $who at ${fmt.format(Date(rec.dateMs))}"
        }
    }

    private fun buildPlainLocationText(): String {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return "Location permission not granted."
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: Location? = null
        for (p in lm.getProviders(true)) {
            @Suppress("MissingPermission")
            val l = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (best == null || l.time > best.time) best = l
        }
        return if (best == null) {
            "No cached GPS fix available right now."
        } else {
            "${config.deviceName} Location: https://maps.google.com/?q=${best.latitude},${best.longitude} (±${best.accuracy.toInt()}m)"
        }
    }

    private fun sendLocationCard() {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Location permission not granted in Allioyth Dashboard."))
            return
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = lm.getProviders(true)
        var best: Location? = null
        for (p in providers) {
            @Suppress("MissingPermission")
            val l = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (best == null || l.time > best.time) best = l
        }
        if (best == null) {
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "📍 No cached GPS fix available right now."))
        } else {
            val mapUrl = "https://maps.google.com/?q=${best.latitude},${best.longitude}"
            val msg = "📍 <b>DEVICE LOCATION</b>  ·  <i>${CardFormatter.esc(config.deviceName)}</i>\n\n<blockquote>Lat: <code>${best.latitude}</code>\nLng: <code>${best.longitude}</code>\nAccuracy: <code>${best.accuracy.toInt()}m</code></blockquote>\n\n🗺️ <a href=\"$mapUrl\">Open in Google Maps</a>"
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg))
        }
    }

    fun startLoudRing() {
        stopLoudRing()
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val rt = RingtoneManager.getRingtone(context, uri)
            rt.audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            rt.play()
            alarmRingtone = rt
            scope.launch {
                delay(25_000L)
                stopLoudRing()
            }
        }
    }

    fun stopLoudRing() {
        runCatching { alarmRingtone?.stop() }
        alarmRingtone = null
    }

    // --- 8. Native OTA Auto-Updater (Google Drive Manifest + Telegram Remote Update) ---
    fun notifyIfJustUpdated() {
        val currentCode = com.allioyth.forward.BuildConfig.VERSION_CODE
        val currentName = com.allioyth.forward.BuildConfig.VERSION_NAME
        val prevCode = config.lastSeenVersionCode
        if (prevCode in 1 until currentCode && config.isConfigured()) {
            config.lastSeenVersionCode = currentCode
            config.dismissedUpdateCode = 0
            scope.launch {
                val t = getTelemetry()
                val msg = "🎉 <b>ALLIOYTH UPDATED</b>  ·  <i>v${CardFormatter.esc(currentName)}</i>\n\n<blockquote>Updated cleanly to <b>v${CardFormatter.esc(currentName)}</b> (build $currentCode).\nAll settings, PIN &amp; Bot Token were preserved and service auto-restarted!</blockquote>\n\n${CardFormatter.minimalFooter(t)}"
                deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, silent = false))
                db.addLog("OK", "OTA", "Updated to v$currentName (build $currentCode)")
            }
        } else if (prevCode != currentCode) {
            config.lastSeenVersionCode = currentCode
        }
    }

    fun checkUpdateInBackground() {
        if (!config.autoUpdateEnabled) return
        val now = System.currentTimeMillis()
        if (now - config.lastUpdateCheckMs < 6 * 3_600_000L) return
        config.lastUpdateCheckMs = now
        scope.launch {
            val res = com.allioyth.forward.update.AppUpdateManager.checkForUpdate(
                config.updateManifestUrl,
                com.allioyth.forward.BuildConfig.VERSION_CODE
            )
            val m = res.manifest ?: return@launch
            if (!res.ok || !res.updateAvailable) return@launch
            if (config.lastNotifiedUpdateCode >= m.versionCode) return@launch

            config.lastNotifiedUpdateCode = m.versionCode
            com.allioyth.forward.update.AppUpdateManager.postUpdateNotification(context, m, null)
            db.addLog("OK", "OTA", "Update v${m.versionName} available")

            if (config.isConfigured()) {
                val t = getTelemetry()
                val logHtml = if (m.changelog.isNotBlank()) "\n\n<blockquote>${CardFormatter.esc(m.changelog.take(500))}</blockquote>" else ""
                val msg = "⬆️ <b>UPDATE AVAILABLE</b>  ·  <i>Allioyth v${CardFormatter.esc(m.versionName)}</i>\nInstalled: <code>v${CardFormatter.esc(com.allioyth.forward.BuildConfig.VERSION_NAME)}</code>  →  Latest: <code>v${CardFormatter.esc(m.versionName)}</code>$logHtml\n<i>All settings, PIN &amp; Bot Token will be preserved.</i>\n\n${CardFormatter.minimalFooter(t)}"
                deliverOrQueue(
                    CardFormatter.buildSendPayload(
                        config.chatId,
                        msg,
                        silent = isQuiet(),
                        replyMarkup = CardFormatter.updateNowMarkup(m.versionName)
                    )
                )
            }
        }
    }

    private fun handleUpdateCommand(rawArg: String) {
        val wantInstall = rawArg.trim().lowercase().let { it == "now" || it == "install" || it == "yes" }
        val curName = com.allioyth.forward.BuildConfig.VERSION_NAME
        val curCode = com.allioyth.forward.BuildConfig.VERSION_CODE
        val check = com.allioyth.forward.update.AppUpdateManager.checkForUpdate(config.updateManifestUrl, curCode)
        if (!check.ok || check.manifest == null) {
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Could not check for updates (${CardFormatter.esc(check.error)}).\nInstalled: <code>v$curName</code> (build $curCode)"))
            return
        }
        val m = check.manifest
        if (!check.updateAvailable) {
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "✅ <b>Allioyth is up to date!</b>\nInstalled: <code>v$curName</code> (build $curCode)  ·  Latest: <code>v${CardFormatter.esc(m.versionName)}</code>"))
            return
        }
        if (!wantInstall) {
            val logHtml = if (m.changelog.isNotBlank()) "\n\n<blockquote>${CardFormatter.esc(m.changelog.take(500))}</blockquote>" else ""
            val modeNote = if (com.allioyth.forward.update.AppUpdateManager.isDeviceOwner(context)) {
                "⚡ <i>Device Owner active — tapping below installs silently with zero tap on phone!</i>"
            } else {
                "<i>Tapping below downloads &amp; verifies SHA-256 remotely and opens the 1-tap Update screen on the phone (settings &amp; PIN kept).</i>"
            }
            val msg = "⬆️ <b>UPDATE AVAILABLE</b>  ·  <i>Allioyth v${CardFormatter.esc(m.versionName)}</i>\nInstalled: <code>v$curName</code>  →  Latest: <code>v${CardFormatter.esc(m.versionName)}</code>$logHtml\n$modeNote"
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, msg, replyMarkup = CardFormatter.updateNowMarkup(m.versionName)))
            return
        }

        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⬇️ Downloading &amp; verifying <b>Allioyth v${CardFormatter.esc(m.versionName)}</b> on <b>${CardFormatter.esc(config.deviceName)}</b>…"))
        val dl = com.allioyth.forward.update.AppUpdateManager.downloadAndVerifyApk(context, m)
        if (!dl.ok || dl.file == null) {
            db.addLog("ERR", "OTA", "Download failed: ${dl.error}")
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚠️ Update download failed: <code>${CardFormatter.esc(dl.error)}</code>"))
            return
        }
        val sizeMb = String.format(Locale.US, "%.1f MB", dl.file.length() / (1024.0 * 1024.0))
        db.addLog("OK", "OTA", "Verified v${m.versionName} ($sizeMb)")

        // Path 1: Official Android Device Owner silent install (zero tap!)
        if (com.allioyth.forward.update.AppUpdateManager.installSilentlyIfDeviceOwner(context, dl.file)) {
            deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "⚡ <b>SHA-256 Verified ($sizeMb)</b> — installing <b>v${CardFormatter.esc(m.versionName)}</b> silently via Device Owner!\nAllioyth will auto-restart and confirm in ~10s."))
            return
        }

        // Path 2: Standard Android phone — open native installer + post tap-to-install notification
        val permOk = com.allioyth.forward.update.AppUpdateManager.canInstallPackages(context)
        val launched = if (permOk) com.allioyth.forward.update.AppUpdateManager.launchInstaller(context, dl.file) else false
        com.allioyth.forward.update.AppUpdateManager.postUpdateNotification(context, m, dl.file)
        val detail = when {
            !permOk -> "⚠️ Allow <b>Install unknown apps</b> for Allioyth once on the phone (notification posted — tap it to finish in 1 tap)."
            launched -> "📲 Native <b>Update</b> dialog opened on phone (also pinned in notification bar). Tap <b>Update</b> once — all settings, PIN &amp; Bot Token stay intact!"
            else -> "📲 Verified APK ready in phone notification bar — tap it to install <b>v${CardFormatter.esc(m.versionName)}</b> (keeps all settings &amp; PIN)."
        }
        deliverOrQueue(CardFormatter.buildSendPayload(config.chatId, "✅ <b>Downloaded &amp; SHA-256 Verified ($sizeMb)</b>\n<blockquote>$detail</blockquote>"))
    }

    fun sendTestCard(onResult: (Boolean, String) -> Unit) {
        if (!config.isConfigured()) {
            onResult(false, "Enter Bot Token & Chat ID in Settings first")
            return
        }
        scope.launch {
            val t = getTelemetry()
            val simTag = ContactsHelper.getActiveSimBadge(context)
            val msg = "✅ <b>ALLIOYTH CONNECTED</b>  ·  <i>Native APK v${CardFormatter.esc(com.allioyth.forward.BuildConfig.VERSION_NAME)}</i>\n👤 <b>${CardFormatter.esc(t.deviceName)}</b>\n\n<blockquote>WhatsApp Voice, Photos &amp; PDFs · /sms · Voice Swipe-Reply · Overheat Alarm · 1-Tap Mute · Away Mode · Auto-Translate · Dual-SIM · Storage Cleaner · OTA Auto-Updater.</blockquote>\n\n${CardFormatter.minimalFooter(t, simTag)}"
            val res = api.postTelegram(config.botToken, "sendMessage", CardFormatter.buildSendPayload(config.chatId, msg).toString())
            if (res.code == 200) {
                db.addLog("OK", "Test", "Test card delivered")
                onResult(true, "Test card delivered to Telegram!")
            } else {
                db.addLog("ERR", "Test", "HTTP ${res.code}")
                onResult(false, "Failed (HTTP ${res.code}): ${res.body.take(80)}")
            }
        }
    }
}

