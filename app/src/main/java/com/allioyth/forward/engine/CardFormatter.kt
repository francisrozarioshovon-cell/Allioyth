package com.allioyth.forward.engine

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

data class DeviceTelemetry(
    val deviceName: String,
    val batteryPct: Int,
    val isCharging: Boolean,
    val tempC: String = "N/A",
    val powerSource: String = "Battery"
)

data class ResolvedCaller(
    val displayName: String,
    val rawNumber: String = "",
    val source: CallerSource = CallerSource.NONE,
    val carrier: String = "",
    val spamScore: Int = 0
)

enum class CallerSource { NONE, CONTACTS, TRUECALLER }

object CardFormatter {

    private val TRACKING_PARAM_REGEX = Regex(
        "([?&])(utm_[a-zA-Z0-9_]+|fbclid|gclid|igshid|mc_cid|mc_eid|si)=[^&\\s<>\"]*"
    )
    private val URL_REGEX = Regex("https?://[^\\s<>\"]+")
    private val GROUP_TITLE_REGEX = Regex("^([^:]{2,40}): ([^:]{1,40})$")
    private val BIDI_REGEX = Regex("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]")
    private val PHONE_LIKE_REGEX = Regex("^\\s*\\+?[0-9][0-9\\s().-]{5,22}$")
    private val PHONE_EXTRACT_REGEX = Regex("(?<![0-9])(\\+?[0-9][0-9\\s().-]{6,20}[0-9])(?![0-9])")
    private val GENERIC_SENDER_REGEX = Regex(
        "^(unknown|unknown caller|unknown number|unknown sender|private|private number|restricted|withheld|missed call|missed voice call|missed video call|incoming call|outgoing call|ongoing call|new message|messages|messaging|phone|dialer|call|caller|voicemail)$",
        RegexOption.IGNORE_CASE
    )

    fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    fun stripBidi(raw: String): String =
        raw.replace(BIDI_REGEX, "").replace('\u00A0', ' ').trim()

    fun isPhoneLike(raw: String): Boolean {
        val clean = stripBidi(raw)
        if (!PHONE_LIKE_REGEX.matches(clean)) return false
        val d = clean.filter { it.isDigit() }
        return d.length in 7..15
    }

    fun isGenericOrUnknownSender(raw: String): Boolean {
        val clean = stripBidi(raw)
        return clean.isBlank() || GENERIC_SENDER_REGEX.matches(clean)
    }

    fun extractPhoneNumber(raw: String): String? {
        val clean = stripBidi(raw)
        if (isPhoneLike(clean)) return clean
        for (m in PHONE_EXTRACT_REGEX.findAll(clean)) {
            val cand = m.groupValues[1].trim()
            val digits = cand.filter { it.isDigit() }
            if (digits.length in 7..15) {
                // Skip obvious dates like 2026-12-23 or times
                if (Regex("^20[0-9]{2}[-/.][0-1][0-9][-/.][0-3][0-9]$").matches(cand)) continue
                return cand
            }
        }
        return null
    }

    fun normalizeWaDigits(raw: String): String? {
        val d = stripBidi(raw).filter { it.isDigit() }
        if (d.length !in 7..15) return null
        return if (d.length == 11 && d.startsWith("01")) "88$d" else d
    }

    fun tidyLinksHtml(raw: String): String {
        val sb = StringBuilder()
        var last = 0
        for (m in URL_REGEX.findAll(raw)) {
            sb.append(esc(raw.substring(last, m.range.first)))
            var u = m.value
            val trailMatch = Regex("[.,;:!?)]+$").find(u)
            val trail = trailMatch?.value.orEmpty()
            if (trail.isNotEmpty()) u = u.dropLast(trail.length)
            u = cleanTrackingParams(u)
            sb.append("<a href=\"").append(esc(u).replace("\"", "&quot;")).append("\">🔗 Open Link</a>")
            sb.append(esc(trail))
            last = m.range.last + 1
        }
        sb.append(esc(raw.substring(last)))
        return sb.toString()
    }

    fun cleanTrackingParams(url: String): String {
        val qIdx = url.indexOf('?')
        if (qIdx < 0) return url
        val base = url.substring(0, qIdx)
        val params = url.substring(qIdx + 1).split('&').filter { part ->
            val low = part.lowercase()
            part.isNotBlank() && !(low.startsWith("utm_") || low.startsWith("fbclid=") ||
                low.startsWith("gclid=") || low.startsWith("igshid=") ||
                low.startsWith("mc_cid=") || low.startsWith("mc_eid=") || low.startsWith("si="))
        }
        return if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
    }

    fun isQuietHour(enabled: Boolean, startHour: Int, endHour: Int, currentHour: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): Boolean {
        if (!enabled || startHour == endHour) return false
        return if (startHour < endHour) {
            currentHour in startHour until endHour
        } else {
            currentHour >= startHour || currentHour < endHour
        }
    }

    // Option 1: Minimal Footer (device name + optional SIM tag; battery appears ONLY when charging or <= 30%)
    fun minimalFooter(t: DeviceTelemetry, simBadge: String = ""): String {
        val batSeg = when {
            t.isCharging -> if (t.batteryPct >= 0) "  ·  ⚡ ${t.batteryPct}%" else "  ·  ⚡"
            t.batteryPct in 0..30 -> "  ·  🪫 ${t.batteryPct}%"
            else -> ""
        }
        val simSeg = if (simBadge.isNotBlank()) "  ·  ${esc(simBadge)}" else ""
        return "<i>${esc(t.deviceName)}$simSeg$batSeg</i>"
    }

    fun formatDuration(seconds: Long): String {
        val s = seconds.coerceAtLeast(1L)
        val h = s / 3600
        val m = (s % 3600) / 60
        val r = s % 60
        return when {
            h > 0 -> "${h}h ${m}m ${r}s"
            m > 0 -> "${m}m ${r}s"
            else -> "${r}s"
        }
    }

    fun appHeader(appName: String, tag: String): String {
        val h = esc(appName)
        return when (tag) {
            "OTP" -> "🔐 <b>OTP · BANK</b>  ·  <i>$h</i>"
            "SMS" -> "💬 <b>SMS</b>  ·  <i>$h</i>"
            "IMPORTANT" -> "🔔 <b>PRIORITY</b>  ·  <i>$h</i>"
            else -> {
                val low = appName.lowercase()
                val icon = when {
                    "whatsapp" in low -> "🟢"
                    "messenger" in low -> "🔵"
                    "facebook" in low -> "📘"
                    "instagram" in low || "threads" in low || "discord" in low -> "🟣"
                    "twitter" in low || low == "x" -> "⚫"
                    "gmail" in low -> "🔴"
                    "mail" in low || "outlook" in low || "proton" in low -> "✉️"
                    "linkedin" in low || "teams" in low || "slack" in low -> "🔷"
                    else -> "💬"
                }
                "$icon <b>$h</b>"
            }
        }
    }

    fun formatCallerHtml(caller: ResolvedCaller): String {
        val num = stripBidi(caller.rawNumber)
        val display = stripBidi(caller.displayName)
        return when (caller.source) {
            CallerSource.TRUECALLER -> {
                val src = if (caller.carrier.isNotBlank()) "Truecaller · ${caller.carrier}" else "Truecaller"
                if (caller.spamScore > 0) {
                    if (num.isNotBlank()) {
                        "🚨 <b>SPAM</b> <code>Score ${caller.spamScore}</code>  ·  <b>${esc(display)}</b>\n📞 <code>${esc(num)}</code>  <i>(${esc(src)})</i>"
                    } else {
                        "🚨 <b>SPAM</b> <code>Score ${caller.spamScore}</code>  ·  <b>${esc(display)}</b>"
                    }
                } else {
                    if (num.isNotBlank()) {
                        "👤 <b>${esc(display)}</b>  <code>${esc(num)}</code>\n🔎 <i>${esc(src)}</i>"
                    } else {
                        "👤 <b>${esc(display)}</b>\n🔎 <i>${esc(src)}</i>"
                    }
                }
            }
            CallerSource.CONTACTS -> {
                if (num.isNotBlank() && display != num) {
                    "👤 <b>${esc(display)}</b>  <code>${esc(num)}</code>"
                } else {
                    "👤 <b>${esc(display)}</b>"
                }
            }
            CallerSource.NONE -> {
                val label = num.ifBlank { display }.ifBlank { "Private Number" }
                if (isPhoneLike(label)) "📞 <code>${esc(label)}</code>" else "👤 <b>${esc(label)}</b>"
            }
        }
    }

    fun formatNotifSenderHtml(title: String, tag: String, resolved: ResolvedCaller?): String {
        if (resolved != null && (resolved.source != CallerSource.NONE || resolved.rawNumber.isNotBlank())) {
            return formatCallerHtml(resolved)
        }
        val cleanTitle = stripBidi(title)
        if (isPhoneLike(cleanTitle)) return "📞 <code>${esc(cleanTitle)}</code>"
        val grp = GROUP_TITLE_REGEX.find(cleanTitle)
        if (grp != null) {
            return "👥 <b>${esc(grp.groupValues[1])}</b>  ›  <i>${esc(grp.groupValues[2])}</i>"
        }
        return if (tag == "OTP") "🏦 <b>${esc(cleanTitle)}</b>" else "👤 <b>${esc(cleanTitle)}</b>"
    }

    fun needsTranslation(text: String): Boolean {
        val clean = text.trim()
        if (clean.length < 3) return false
        // Detect Bengali, Arabic, Devanagari, CJK, Cyrillic, etc. non-Latin scripts
        return clean.any { ch ->
            ch.code in 0x0980..0x09FF || // Bengali
                ch.code in 0x0600..0x06FF || // Arabic
                ch.code in 0x0900..0x097F || // Devanagari
                ch.code in 0x4E00..0x9FFF || // CJK
                ch.code in 0x0400..0x04FF    // Cyrillic
        }
    }

    fun missedCallMarkup(rawNumber: String): JSONObject? {
        val wa = normalizeWaDigits(rawNumber) ?: return null
        val cleanNum = rawNumber.filter { it.isDigit() || it == '+' }.take(20)
        val row = JSONArray().apply {
            put(JSONObject().put("text", "💬 WhatsApp").put("url", "https://wa.me/$wa"))
            if (cleanNum.isNotBlank()) {
                put(JSONObject().put("text", "🔍 Lookup").put("callback_data", "lookup $cleanNum"))
            }
        }
        return JSONObject().put("inline_keyboard", JSONArray().put(row))
    }

    fun muteCardMarkup(senderKey: String): JSONObject? {
        val clean = stripBidi(senderKey).replace(Regex("[\\r\\n]+"), " ").trim().take(42)
        if (clean.isBlank()) return null
        val row = JSONArray().put(
            JSONObject().put("text", "🔇 Mute").put("callback_data", "mutecard $clean")
        )
        return JSONObject().put("inline_keyboard", JSONArray().put(row))
    }

    fun unmuteCardMarkup(senderKey: String): JSONObject? {
        val clean = stripBidi(senderKey).replace(Regex("[\\r\\n]+"), " ").trim().take(42)
        if (clean.isBlank()) return null
        val row = JSONArray().put(
            JSONObject().put("text", "🔔 Unmute").put("callback_data", "unmute $clean")
        )
        return JSONObject().put("inline_keyboard", JSONArray().put(row))
    }

    fun cleanupConfirmMarkup(days: Int): JSONObject {
        val row = JSONArray().put(
            JSONObject().put("text", "🧹 Clean Files Older Than ${days}d").put("callback_data", "cleanup confirm $days")
        )
        return JSONObject().put("inline_keyboard", JSONArray().put(row))
    }

    fun updateNowMarkup(versionName: String): JSONObject {
        val row = JSONArray().put(
            JSONObject().put("text", "⬇️ Download & Install v$versionName").put("callback_data", "update now")
        )
        return JSONObject().put("inline_keyboard", JSONArray().put(row))
    }

    fun healthRetryMarkup(): JSONObject {
        val row = JSONArray().put(
            JSONObject().put("text", "🛠️ Check Health").put("callback_data", "health")
        )
        return JSONObject().put("inline_keyboard", JSONArray().put(row))
    }

    fun buildSendPayload(
        chatId: String,
        htmlText: String,
        silent: Boolean = false,
        replyMarkup: JSONObject? = null,
        editMessageId: Long? = null
    ): JSONObject {
        return JSONObject().apply {
            put("chat_id", chatId)
            if (editMessageId != null && editMessageId > 0L) {
                put("message_id", editMessageId)
            } else if (silent) {
                put("disable_notification", true)
            }
            put("text", htmlText)
            put("parse_mode", "HTML")
            put("disable_web_page_preview", true)
            if (replyMarkup != null) put("reply_markup", replyMarkup)
        }
    }

    fun formatVoiceCard(
        appName: String,
        senderHtml: String,
        duration: String,
        transcript: String,
        engineLabel: String,
        telemetry: DeviceTelemetry
    ): String {
        val durBadge = if (duration.isNotBlank()) "  <code>${esc(duration)}</code>" else ""
        val bodyHtml = transcript.take(2400).lines().joinToString("\n") { line ->
            val enMatch = Regex("^EN:\\s*(.+)$").find(line)
            if (enMatch != null) "<i>🇬🇧 ${esc(enMatch.groupValues[1])}</i>" else esc(line)
        }
        val bqOpen = if (transcript.length > 280) "<blockquote expandable>" else "<blockquote>"
        val engTag = if (engineLabel.isNotBlank()) "  ·  ${esc(engineLabel)}" else ""
        return "🎤 <b>VOICE NOTE</b>  ·  <i>${esc(appName)}</i>$durBadge\n$senderHtml\n\n$bqOpen$bodyHtml</blockquote>\n\n<i>${esc(telemetry.deviceName)}$engTag</i>"
    }
}
