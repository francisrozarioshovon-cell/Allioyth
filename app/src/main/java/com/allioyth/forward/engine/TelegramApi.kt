package com.allioyth.forward.engine

import android.util.Base64
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class HttpResult(val code: Int, val body: String)

data class TcLookupResult(
    val httpCode: Int,
    val name: String = "",
    val carrier: String = "",
    val spamScore: Int = 0
)

class TelegramApi {

    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            val v4 = all.filterIsInstance<Inet4Address>()
            return v4.ifEmpty { all }
        }
    }

    private val client = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    private val pollClient = client.newBuilder()
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    private val mediaClient = client.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun postTelegram(botToken: String, method: String, payloadJson: String): HttpResult {
        if (botToken.isBlank()) return HttpResult(0, "Missing Bot Token")
        val url = "https://api.telegram.org/bot$botToken/$method"
        val req = Request.Builder()
            .url(url)
            .post(payloadJson.toRequestBody(jsonMedia))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                HttpResult(resp.code, resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            HttpResult(0, e.message.orEmpty())
        }
    }

    fun sendVoice(botToken: String, chatId: String, audioFile: File, captionHtml: String): HttpResult {
        if (botToken.isBlank() || !audioFile.exists() || audioFile.length() < 64L) return HttpResult(0, "Missing file/token")
        val low = audioFile.name.lowercase()
        val isVoiceOgg = low.endsWith(".opus") || low.endsWith(".ogg")
        val endpoint = if (isVoiceOgg) "sendVoice" else "sendAudio"
        val fieldName = if (isVoiceOgg) "voice" else "audio"
        val mime = when {
            isVoiceOgg -> "audio/ogg"
            low.endsWith(".mp3") -> "audio/mpeg"
            low.endsWith(".aac") -> "audio/aac"
            low.endsWith(".amr") -> "audio/amr"
            else -> "audio/mp4"
        }
        val fname = if (low.endsWith(".opus")) audioFile.name.dropLast(5) + ".ogg" else audioFile.name
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId)
            .apply {
                if (captionHtml.isNotBlank()) {
                    addFormDataPart("caption", captionHtml)
                    addFormDataPart("parse_mode", "HTML")
                }
            }
            .addFormDataPart(fieldName, fname, audioFile.asRequestBody(mime.toMediaType()))
            .build()
        val req = Request.Builder()
            .url("https://api.telegram.org/bot$botToken/$endpoint")
            .post(body)
            .build()
        return try {
            mediaClient.newCall(req).execute().use { resp ->
                HttpResult(resp.code, resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            HttpResult(0, e.message.orEmpty())
        }
    }

    fun getUpdates(botToken: String, offset: Long): HttpResult {
        val qs = buildString {
            append("timeout=25&allowed_updates=%5B%22message%22%2C%22callback_query%22%5D")
            if (offset > 0L) append("&offset=$offset")
        }
        val req = Request.Builder()
            .url("https://api.telegram.org/bot$botToken/getUpdates?$qs")
            .get()
            .build()
        return try {
            pollClient.newCall(req).execute().use { resp ->
                HttpResult(resp.code, resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            HttpResult(0, e.message.orEmpty())
        }
    }

    fun queryTruecaller(digits: String, token: String, country: String = "BD"): TcLookupResult {
        val q = URLEncoder.encode(digits, "UTF-8")
        val c = URLEncoder.encode(country.ifBlank { "BD" }, "UTF-8")
        val url = "https://search5-noneu.truecaller.com/v2/search?q=$q&countryCode=$c&type=4&locAddr=&encoding=json"
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Accept", "application/json")
            .addHeader("User-Agent", "Truecaller/14.20.7 (Android;10)")
            .get()
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code != 200) return TcLookupResult(resp.code)
                val obj = JSONObject(raw)
                val data = obj.optJSONArray("data")
                if (data == null || data.length() == 0) return TcLookupResult(200)
                val first = data.optJSONObject(0) ?: return TcLookupResult(200)
                val name = first.optString("name", "").trim()
                val carrier = first.optJSONArray("phones")?.optJSONObject(0)?.optString("carrier", "")?.trim().orEmpty()
                val spam = first.optJSONObject("spamInfo")?.optInt("spamScore", 0) ?: first.optInt("spamScore", 0)
                TcLookupResult(200, name, carrier, spam)
            }
        } catch (_: Exception) {
            TcLookupResult(0)
        }
    }

    fun transcribeGemini(audioFile: File, apiKey: String, model: String, style: String): Pair<String, String> {
        val prompt = when (style) {
            "english" -> "Listen to this WhatsApp voice message and translate it into clear, natural English text. Output ONLY the translated text."
            "original" -> "Transcribe this WhatsApp voice message verbatim in its spoken language (Bengali script for Bangla, English for English). Output ONLY the transcription."
            else -> "Transcribe this WhatsApp voice message accurately in its spoken language (Bengali script for Bangla, English for English). If spoken in Bengali or longer than 20 words, add a blank line followed by 'EN: ' and a concise 1-sentence English summary. Output ONLY the transcript (and EN line if applicable)."
        }
        return try {
            val b64 = Base64.encodeToString(audioFile.readBytes(), Base64.NO_WRAP)
            val payload = JSONObject().put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", prompt))
                            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/ogg").put("data", b64)))
                    )
                )
            ).put(
                "generationConfig",
                JSONObject().put("temperature", 0.1).put("maxOutputTokens", 512)
            )
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            val req = Request.Builder().url(url).post(payload.toString().toRequestBody(jsonMedia)).build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code != 200) return "" to "Gemini HTTP ${resp.code}"
                val cands = JSONObject(raw).optJSONArray("candidates") ?: return "" to "Empty Gemini response"
                val parts = cands.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: return "" to "No parts"
                val sb = StringBuilder()
                for (i in 0 until parts.length()) {
                    val t = parts.optJSONObject(i)?.optString("text", "")?.trim().orEmpty()
                    if (t.isNotEmpty()) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(t)
                    }
                }
                sb.toString().trim() to ""
            }
        } catch (e: Exception) {
            "" to (e.message ?: "Gemini error")
        }
    }

    fun transcribeGroq(audioFile: File, apiKey: String, model: String = "whisper-large-v3-turbo"): Pair<String, String> {
        return try {
            val fname = audioFile.name.let { if (it.endsWith(".opus", true)) it.dropLast(5) + ".ogg" else it }
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart("response_format", "json")
                .addFormDataPart("file", fname, audioFile.asRequestBody("audio/ogg".toMediaType()))
                .build()
            val req = Request.Builder()
                .url("https://api.groq.com/openai/v1/audio/transcriptions")
                .addHeader("Authorization", "Bearer $apiKey")
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code != 200) return "" to "Groq HTTP ${resp.code}"
                val txt = JSONObject(raw).optString("text", "").trim()
                txt to ""
            }
        } catch (e: Exception) {
            "" to (e.message ?: "Groq error")
        }
    }

    fun sendPhoto(botToken: String, chatId: String, photoFile: File, captionHtml: String, replyMarkup: JSONObject? = null): HttpResult {
        if (botToken.isBlank() || !photoFile.exists() || photoFile.length() < 64L) return HttpResult(0, "Missing file/token")
        val mime = when {
            photoFile.name.endsWith(".png", true) -> "image/png"
            photoFile.name.endsWith(".webp", true) -> "image/webp"
            else -> "image/jpeg"
        }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId)
            .apply {
                if (captionHtml.isNotBlank()) {
                    addFormDataPart("caption", captionHtml)
                    addFormDataPart("parse_mode", "HTML")
                }
                if (replyMarkup != null) {
                    addFormDataPart("reply_markup", replyMarkup.toString())
                }
            }
            .addFormDataPart("photo", photoFile.name, photoFile.asRequestBody(mime.toMediaType()))
            .build()
        val req = Request.Builder()
            .url("https://api.telegram.org/bot$botToken/sendPhoto")
            .post(body)
            .build()
        return try {
            mediaClient.newCall(req).execute().use { resp ->
                HttpResult(resp.code, resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            HttpResult(0, e.message.orEmpty())
        }
    }

    fun sendDocument(
        botToken: String,
        chatId: String,
        docFile: File,
        captionHtml: String,
        replyMarkup: JSONObject? = null,
        displayFileName: String = ""
    ): HttpResult {
        if (botToken.isBlank() || !docFile.exists() || docFile.length() < 32L) return HttpResult(0, "Missing file/token")
        val fname = displayFileName.ifBlank { docFile.name }
        val mime = when {
            fname.endsWith(".pdf", true) -> "application/pdf"
            fname.endsWith(".jpg", true) || fname.endsWith(".jpeg", true) -> "image/jpeg"
            fname.endsWith(".png", true) -> "image/png"
            fname.endsWith(".webp", true) -> "image/webp"
            else -> "application/octet-stream"
        }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId)
            .apply {
                if (captionHtml.isNotBlank()) {
                    addFormDataPart("caption", captionHtml)
                    addFormDataPart("parse_mode", "HTML")
                }
                if (replyMarkup != null) {
                    addFormDataPart("reply_markup", replyMarkup.toString())
                }
            }
            .addFormDataPart("document", fname, docFile.asRequestBody(mime.toMediaType()))
            .build()
        val req = Request.Builder()
            .url("https://api.telegram.org/bot$botToken/sendDocument")
            .post(body)
            .build()
        return try {
            mediaClient.newCall(req).execute().use { resp ->
                HttpResult(resp.code, resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            HttpResult(0, e.message.orEmpty())
        }
    }

    fun downloadTelegramFile(botToken: String, fileId: String, destFile: File): Boolean {
        if (botToken.isBlank() || fileId.isBlank()) return false
        return try {
            val metaReq = Request.Builder()
                .url("https://api.telegram.org/bot$botToken/getFile?file_id=${URLEncoder.encode(fileId, "UTF-8")}")
                .get()
                .build()
            val filePath = client.newCall(metaReq).execute().use { resp ->
                if (resp.code != 200) return false
                val obj = JSONObject(resp.body?.string().orEmpty())
                obj.optJSONObject("result")?.optString("file_path", "").orEmpty()
            }
            if (filePath.isBlank()) return false

            val dlReq = Request.Builder()
                .url("https://api.telegram.org/file/bot$botToken/$filePath")
                .get()
                .build()
            client.newCall(dlReq).execute().use { resp ->
                if (resp.code != 200) return false
                val bytes = resp.body?.bytes() ?: return false
                destFile.writeBytes(bytes)
                destFile.length() > 32L
            }
        } catch (_: Exception) {
            false
        }
    }

    fun translateToEnglishGemini(text: String, apiKey: String, model: String): String {
        if (apiKey.isBlank() || text.isBlank()) return ""
        return try {
            val prompt = "Translate the following message into concise, natural English. Output ONLY the English translation without quotes or commentary:\n\n${text.take(1000)}"
            val payload = JSONObject().put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            ).put(
                "generationConfig",
                JSONObject().put("temperature", 0.1).put("maxOutputTokens", 256)
            )
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            val req = Request.Builder().url(url).post(payload.toString().toRequestBody(jsonMedia)).build()
            client.newCall(req).execute().use { resp ->
                if (resp.code != 200) return ""
                val raw = resp.body?.string().orEmpty()
                val parts = JSONObject(raw).optJSONArray("candidates")
                    ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: return ""
                parts.optJSONObject(0)?.optString("text", "")?.trim().orEmpty()
            }
        } catch (_: Exception) {
            ""
        }
    }

    companion object {
        fun extractMessageId(respBody: String): Long {
            return runCatching {
                JSONObject(respBody).optJSONObject("result")?.optLong("message_id", 0L) ?: 0L
            }.getOrDefault(0L)
        }
    }
}
