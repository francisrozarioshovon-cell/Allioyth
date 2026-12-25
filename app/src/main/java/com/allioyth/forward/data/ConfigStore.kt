package com.allioyth.forward.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject

class ConfigStore(context: Context) {

    private val prefs: SharedPreferences = createSecurePrefs(context.applicationContext)

    private fun createSecurePrefs(ctx: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                ctx,
                "allioyth_secure_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            // Safe fallback on older EMUI 9 Keystore quirks
            ctx.getSharedPreferences("allioyth_fallback_prefs", Context.MODE_PRIVATE)
        }
    }

    var botToken: String
        get() = prefs.getString("bot_token", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("bot_token", v.trim()).apply()

    var chatId: String
        get() = prefs.getString("chat_id", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("chat_id", v.trim()).apply()

    var deviceName: String
        get() = prefs.getString("device_name", "")?.trim().takeIf { !it.isNullOrBlank() } ?: Build.MODEL
        set(v) = prefs.edit().putString("device_name", v.trim()).apply()

    var forwardingEnabled: Boolean
        get() = prefs.getBoolean("forwarding_enabled", true)
        set(v) = prefs.edit().putBoolean("forwarding_enabled", v).apply()

    var botPollerEnabled: Boolean
        get() = prefs.getBoolean("bot_poller_enabled", true)
        set(v) = prefs.edit().putBoolean("bot_poller_enabled", v).apply()

    var quietHoursEnabled: Boolean
        get() = prefs.getBoolean("quiet_enabled", true)
        set(v) = prefs.edit().putBoolean("quiet_enabled", v).apply()

    var quietStartHour: Int
        get() = prefs.getInt("quiet_start", 0)
        set(v) = prefs.edit().putInt("quiet_start", v.coerceIn(0, 23)).apply()

    var quietEndHour: Int
        get() = prefs.getInt("quiet_end", 7)
        set(v) = prefs.edit().putInt("quiet_end", v.coerceIn(0, 23)).apply()

    var vipRegex: String
        get() = prefs.getString("vip_regex", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("vip_regex", v.trim()).apply()

    var muteRegex: String
        get() = prefs.getString("mute_regex", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("mute_regex", v.trim()).apply()

    // Visual App Filter Picker sets (package names)
    var mutedPackages: Set<String>
        get() = prefs.getStringSet("muted_pkgs", emptySet())?.toSet().orEmpty()
        set(v) = prefs.edit().putStringSet("muted_pkgs", v.toSet()).apply()

    var vipPackages: Set<String>
        get() = prefs.getStringSet("vip_pkgs", emptySet())?.toSet().orEmpty()
        set(v) = prefs.edit().putStringSet("vip_pkgs", v.toSet()).apply()

    var tcToken: String
        get() = prefs.getString("tc_token", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("tc_token", v.trim()).apply()

    var tcCountry: String
        get() = prefs.getString("tc_country", "BD")?.trim().ifNullOrBlank("BD")
        set(v) = prefs.edit().putString("tc_country", v.trim().uppercase()).apply()

    var tcLastErrorCode: Int
        get() = prefs.getInt("tc_last_err", 0)
        set(v) = prefs.edit().putInt("tc_last_err", v).apply()

    var geminiApiKey: String
        get() = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("gemini_api_key", v.trim()).apply()

    var geminiModel: String
        get() = prefs.getString("gemini_model", "gemini-2.5-flash")?.trim().ifNullOrBlank("gemini-2.5-flash")
        set(v) = prefs.edit().putString("gemini_model", v.trim()).apply()

    var groqApiKey: String
        get() = prefs.getString("groq_api_key", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("groq_api_key", v.trim()).apply()

    var voiceStyle: String
        get() = prefs.getString("voice_style", "original+summary")?.trim().ifNullOrBlank("original+summary")
        set(v) = prefs.edit().putString("voice_style", v.trim()).apply()

    var voiceSendAudio: Boolean
        get() = prefs.getBoolean("voice_send_audio", true)
        set(v) = prefs.edit().putBoolean("voice_send_audio", v).apply()

    // WhatsApp Satellite Remote Commands & Battery Milestones (inspired by Satelite_Whatsapp_Hub_v3)
    var waSatelliteEnabled: Boolean
        get() = prefs.getBoolean("wa_satellite_enabled", false)
        set(v) = prefs.edit().putBoolean("wa_satellite_enabled", v).apply()

    var waSatelliteSenders: String
        get() = prefs.getString("wa_satellite_senders", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("wa_satellite_senders", v.trim()).apply()

    var chargeFullAlertEnabled: Boolean
        get() = prefs.getBoolean("charge_full_alert", true)
        set(v) = prefs.edit().putBoolean("charge_full_alert", v).apply()

    var chargeFullNotified: Boolean
        get() = prefs.getBoolean("charge_full_notified", false)
        set(v) = prefs.edit().putBoolean("charge_full_notified", v).apply()

    // v1.3 Feature settings
    var forwardWaPhotos: Boolean
        get() = prefs.getBoolean("fwd_wa_photos", true)
        set(v) = prefs.edit().putBoolean("fwd_wa_photos", v).apply()

    var forwardWaDocs: Boolean
        get() = prefs.getBoolean("fwd_wa_docs", true)
        set(v) = prefs.edit().putBoolean("fwd_wa_docs", v).apply()

    var showMuteButton: Boolean
        get() = prefs.getBoolean("show_mute_btn", true)
        set(v) = prefs.edit().putBoolean("show_mute_btn", v).apply()

    var overheatAlertEnabled: Boolean
        get() = prefs.getBoolean("overheat_alert_enabled", true)
        set(v) = prefs.edit().putBoolean("overheat_alert_enabled", v).apply()

    var overheatThresholdC: Int
        get() = prefs.getInt("overheat_threshold_c", 43)
        set(v) = prefs.edit().putInt("overheat_threshold_c", v.coerceIn(36, 55)).apply()

    var lastOverheatTs: Long
        get() = prefs.getLong("last_overheat_ts", 0L)
        set(v) = prefs.edit().putLong("last_overheat_ts", v).apply()

    var awayModeEnabled: Boolean
        get() = prefs.getBoolean("away_mode_enabled", false)
        set(v) = prefs.edit().putBoolean("away_mode_enabled", v).apply()

    var awayMessage: String
        get() = prefs.getString("away_message", "I'm currently away and will get back to you soon.")?.trim().ifNullOrBlank("I'm currently away and will get back to you soon.")
        set(v) = prefs.edit().putString("away_message", v.trim()).apply()

    var autoTranslateEnabled: Boolean
        get() = prefs.getBoolean("auto_translate_enabled", false)
        set(v) = prefs.edit().putBoolean("auto_translate_enabled", v).apply()

    // PIN Lock & Biometric settings
    var pinEnabled: Boolean
        get() = prefs.getBoolean("pin_enabled", false)
        set(v) = prefs.edit().putBoolean("pin_enabled", v).apply()

    var pinHash: String
        get() = prefs.getString("pin_hash", "").orEmpty()
        set(v) = prefs.edit().putString("pin_hash", v).apply()

    var pinSalt: String
        get() = prefs.getString("pin_salt", "").orEmpty()
        set(v) = prefs.edit().putString("pin_salt", v).apply()

    var lockOnBackground: Boolean
        get() = prefs.getBoolean("lock_on_bg", true)
        set(v) = prefs.edit().putBoolean("lock_on_bg", v).apply()

    // Grace period in seconds before locking in background: 0=Instant, 30, 120, 300
    var autoLockTimeoutSec: Int
        get() = prefs.getInt("auto_lock_timeout_sec", 30)
        set(v) = prefs.edit().putInt("auto_lock_timeout_sec", v.coerceAtLeast(0)).apply()

    var biometricEnabled: Boolean
        get() = prefs.getBoolean("biometric_enabled", true)
        set(v) = prefs.edit().putBoolean("biometric_enabled", v).apply()

    var pinFailedAttempts: Int
        get() = prefs.getInt("pin_failed", 0)
        set(v) = prefs.edit().putInt("pin_failed", v).apply()

    var pinLockoutUntilMs: Long
        get() = prefs.getLong("pin_lockout_until", 0L)
        set(v) = prefs.edit().putLong("pin_lockout_until", v).apply()

    // Runtime telemetry state
    var chargeStartTs: Long
        get() = prefs.getLong("charge_start_ts", 0L)
        set(v) = prefs.edit().putLong("charge_start_ts", v).apply()

    var chargeStartPct: Int
        get() = prefs.getInt("charge_start_pct", -1)
        set(v) = prefs.edit().putInt("charge_start_pct", v).apply()

    var chargeStartTemp: String
        get() = prefs.getString("charge_start_temp", "N/A").orEmpty()
        set(v) = prefs.edit().putString("charge_start_temp", v).apply()

    var lastSosTs: Long
        get() = prefs.getLong("last_sos_ts", 0L)
        set(v) = prefs.edit().putLong("last_sos_ts", v).apply()

    var lastBotOffset: Long
        get() = prefs.getLong("bot_offset", 0L)
        set(v) = prefs.edit().putLong("bot_offset", v).apply()

    var lastAuditDay: String
        get() = prefs.getString("last_audit_day", "").orEmpty()
        set(v) = prefs.edit().putString("last_audit_day", v).apply()

    var lastHealthSlot: String
        get() = prefs.getString("last_health_slot", "").orEmpty()
        set(v) = prefs.edit().putString("last_health_slot", v).apply()

    // OTA Auto-Update state & settings
    var autoUpdateEnabled: Boolean
        get() = prefs.getBoolean("auto_update_enabled", true)
        set(v) = prefs.edit().putBoolean("auto_update_enabled", v).apply()

    var updateManifestUrl: String
        get() = prefs.getString("update_manifest_url", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("update_manifest_url", v.trim()).apply()

    var lastUpdateCheckMs: Long
        get() = prefs.getLong("last_update_check_ms", 0L)
        set(v) = prefs.edit().putLong("last_update_check_ms", v).apply()

    var dismissedUpdateCode: Int
        get() = prefs.getInt("dismissed_update_code", 0)
        set(v) = prefs.edit().putInt("dismissed_update_code", v).apply()

    var lastNotifiedUpdateCode: Int
        get() = prefs.getInt("last_notified_update_code", 0)
        set(v) = prefs.edit().putInt("last_notified_update_code", v).apply()

    var lastSeenVersionCode: Int
        get() = prefs.getInt("last_seen_version_code", 0)
        set(v) = prefs.edit().putInt("last_seen_version_code", v).apply()

    fun isConfigured(): Boolean = botToken.isNotBlank() && chatId.isNotBlank()

    fun exportSettingsJson(): String = JSONObject().apply {
        put("bot_token", botToken)
        put("chat_id", chatId)
        put("device_name", deviceName)
        put("forwarding_enabled", forwardingEnabled)
        put("bot_poller_enabled", botPollerEnabled)
        put("quiet_enabled", quietHoursEnabled)
        put("quiet_start", quietStartHour)
        put("quiet_end", quietEndHour)
        put("vip_regex", vipRegex)
        put("mute_regex", muteRegex)
        put("muted_pkgs", JSONArray(mutedPackages.toList()))
        put("vip_pkgs", JSONArray(vipPackages.toList()))
        put("tc_token", tcToken)
        put("tc_country", tcCountry)
        put("gemini_api_key", geminiApiKey)
        put("gemini_model", geminiModel)
        put("groq_api_key", groqApiKey)
        put("voice_style", voiceStyle)
        put("voice_send_audio", voiceSendAudio)
        put("fwd_wa_photos", forwardWaPhotos)
        put("fwd_wa_docs", forwardWaDocs)
        put("show_mute_btn", showMuteButton)
        put("overheat_alert_enabled", overheatAlertEnabled)
        put("overheat_threshold_c", overheatThresholdC)
        put("away_mode_enabled", awayModeEnabled)
        put("away_message", awayMessage)
        put("auto_translate_enabled", autoTranslateEnabled)
        put("wa_satellite_enabled", waSatelliteEnabled)
        put("wa_satellite_senders", waSatelliteSenders)
        put("charge_full_alert", chargeFullAlertEnabled)
        put("lock_on_bg", lockOnBackground)
        put("auto_lock_timeout_sec", autoLockTimeoutSec)
        put("biometric_enabled", biometricEnabled)
        put("auto_update_enabled", autoUpdateEnabled)
        put("update_manifest_url", updateManifestUrl)
    }.toString()

    fun importSettingsJson(jsonStr: String) {
        val o = JSONObject(jsonStr)
        if (o.has("bot_token")) botToken = o.optString("bot_token", "")
        if (o.has("chat_id")) chatId = o.optString("chat_id", "")
        if (o.has("device_name")) deviceName = o.optString("device_name", "")
        if (o.has("forwarding_enabled")) forwardingEnabled = o.optBoolean("forwarding_enabled", true)
        if (o.has("bot_poller_enabled")) botPollerEnabled = o.optBoolean("bot_poller_enabled", true)
        if (o.has("quiet_enabled")) quietHoursEnabled = o.optBoolean("quiet_enabled", true)
        if (o.has("quiet_start")) quietStartHour = o.optInt("quiet_start", 0)
        if (o.has("quiet_end")) quietEndHour = o.optInt("quiet_end", 7)
        if (o.has("vip_regex")) vipRegex = o.optString("vip_regex", "")
        if (o.has("mute_regex")) muteRegex = o.optString("mute_regex", "")
        if (o.has("muted_pkgs")) {
            val arr = o.optJSONArray("muted_pkgs")
            mutedPackages = if (arr != null) (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.toSet() else emptySet()
        }
        if (o.has("vip_pkgs")) {
            val arr = o.optJSONArray("vip_pkgs")
            vipPackages = if (arr != null) (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.toSet() else emptySet()
        }
        if (o.has("tc_token")) tcToken = o.optString("tc_token", "")
        if (o.has("tc_country")) tcCountry = o.optString("tc_country", "BD")
        if (o.has("gemini_api_key")) geminiApiKey = o.optString("gemini_api_key", "")
        if (o.has("gemini_model")) geminiModel = o.optString("gemini_model", "gemini-2.5-flash")
        if (o.has("groq_api_key")) groqApiKey = o.optString("groq_api_key", "")
        if (o.has("voice_style")) voiceStyle = o.optString("voice_style", "original+summary")
        if (o.has("voice_send_audio")) voiceSendAudio = o.optBoolean("voice_send_audio", true)
        if (o.has("fwd_wa_photos")) forwardWaPhotos = o.optBoolean("fwd_wa_photos", true)
        if (o.has("fwd_wa_docs")) forwardWaDocs = o.optBoolean("fwd_wa_docs", true)
        if (o.has("show_mute_btn")) showMuteButton = o.optBoolean("show_mute_btn", true)
        if (o.has("overheat_alert_enabled")) overheatAlertEnabled = o.optBoolean("overheat_alert_enabled", true)
        if (o.has("overheat_threshold_c")) overheatThresholdC = o.optInt("overheat_threshold_c", 43)
        if (o.has("away_mode_enabled")) awayModeEnabled = o.optBoolean("away_mode_enabled", false)
        if (o.has("away_message")) awayMessage = o.optString("away_message", "")
        if (o.has("auto_translate_enabled")) autoTranslateEnabled = o.optBoolean("auto_translate_enabled", false)
        if (o.has("wa_satellite_enabled")) waSatelliteEnabled = o.optBoolean("wa_satellite_enabled", false)
        if (o.has("wa_satellite_senders")) waSatelliteSenders = o.optString("wa_satellite_senders", "")
        if (o.has("charge_full_alert")) chargeFullAlertEnabled = o.optBoolean("charge_full_alert", true)
        if (o.has("lock_on_bg")) lockOnBackground = o.optBoolean("lock_on_bg", true)
        if (o.has("auto_lock_timeout_sec")) autoLockTimeoutSec = o.optInt("auto_lock_timeout_sec", 30)
        if (o.has("biometric_enabled")) biometricEnabled = o.optBoolean("biometric_enabled", true)
        if (o.has("auto_update_enabled")) autoUpdateEnabled = o.optBoolean("auto_update_enabled", true)
        if (o.has("update_manifest_url")) updateManifestUrl = o.optString("update_manifest_url", "")
    }

    private fun String?.ifNullOrBlank(default: String): String =
        if (this.isNullOrBlank()) default else this
}
