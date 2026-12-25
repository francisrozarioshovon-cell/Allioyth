package com.allioyth.forward.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.allioyth.forward.R
import com.allioyth.forward.ui.MainActivity
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val changelog: String
)

data class UpdateCheckResult(
    val ok: Boolean,
    val updateAvailable: Boolean = false,
    val manifest: UpdateManifest? = null,
    val error: String = ""
)

data class DownloadResult(
    val ok: Boolean,
    val file: File? = null,
    val reusedCache: Boolean = false,
    val error: String = ""
)

object AppUpdateManager {

    const val DEFAULT_MANIFEST_URL =
        "https://raw.githubusercontent.com/francisrozarioshovon-cell/Allioyth/main/version.json"

    private const val UPDATE_CHANNEL_ID = "allioyth_updates"
    private const val UPDATE_NOTIF_ID = 4102

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun parseManifest(rawJson: String): UpdateManifest? = runCatching {
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{")) return null
        val obj = JSONObject(trimmed)
        val code = obj.optInt("versionCode", 0)
        val name = obj.optString("versionName", "").trim()
        val url = obj.optString("apkUrl", "").trim()
        val sha = obj.optString("sha256", "").trim().lowercase(Locale.US)
        val log = obj.optString("changelog", "").trim()
        if (code <= 0 || name.isBlank() || !url.startsWith("https://")) return null
        UpdateManifest(code, name, url, sha, log)
    }.getOrNull()

    fun isUpdateAvailable(manifest: UpdateManifest, currentVersionCode: Int): Boolean =
        manifest.versionCode > currentVersionCode

    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String): Boolean {
        val exp = expectedHex.trim().lowercase(Locale.US)
        if (exp.isBlank()) return true
        if (!file.isFile || file.length() < 64L) return false
        return computeSha256(file).equals(exp, ignoreCase = true)
    }

    fun hasZipMagic(file: File): Boolean = runCatching {
        if (!file.isFile || file.length() < 4L) return false
        val hdr = ByteArray(4)
        FileInputStream(file).use { it.read(hdr) }
        hdr[0] == 0x50.toByte() && hdr[1] == 0x4B.toByte() &&
            hdr[2] == 0x03.toByte() && hdr[3] == 0x04.toByte()
    }.getOrDefault(false)

    fun checkForUpdate(manifestUrl: String, currentVersionCode: Int): UpdateCheckResult {
        val url = manifestUrl.trim().ifBlank { DEFAULT_MANIFEST_URL }
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Cache-Control", "no-cache")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return UpdateCheckResult(false, error = "HTTP ${resp.code}")
                }
                val raw = resp.body?.string().orEmpty()
                val manifest = parseManifest(raw)
                    ?: return UpdateCheckResult(false, error = "Invalid manifest JSON")
                UpdateCheckResult(
                    ok = true,
                    updateAvailable = isUpdateAvailable(manifest, currentVersionCode),
                    manifest = manifest
                )
            }
        } catch (e: Exception) {
            UpdateCheckResult(false, error = e.message ?: "Network error")
        }
    }

    fun getCachedApkFile(context: Context, versionName: String): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val safeVer = versionName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(dir, "Allioyth-v$safeVer.apk")
    }

    fun downloadAndVerifyApk(
        context: Context,
        manifest: UpdateManifest,
        onProgress: ((Int) -> Unit)? = null
    ): DownloadResult {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = getCachedApkFile(context, manifest.versionName)

        // Reuse already verified APK if already downloaded earlier (e.g., via Telegram /update now)
        if (target.isFile && target.length() > 500_000L && hasZipMagic(target) && verifySha256(target, manifest.sha256)) {
            onProgress?.invoke(100)
            return DownloadResult(true, target, reusedCache = true)
        }

        // Prune older cached APKs
        dir.listFiles()?.forEach { if (it.isFile && it != target) runCatching { it.delete() } }

        val tmp = File(dir, "downloading_${System.currentTimeMillis()}.apk")
        return try {
            val req = Request.Builder().url(manifest.apkUrl).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return DownloadResult(false, error = "Download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: return DownloadResult(false, error = "Empty download body")
                val total = body.contentLength()
                var downloaded = 0L
                var lastPct = -1
                body.byteStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            if (total > 0L) {
                                val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 99)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress?.invoke(pct)
                                }
                            }
                        }
                    }
                }
            }

            if (tmp.length() < 500_000L || !hasZipMagic(tmp)) {
                tmp.delete()
                return DownloadResult(false, error = "Downloaded file is not a valid APK (check Drive sharing link)")
            }
            if (!verifySha256(tmp, manifest.sha256)) {
                tmp.delete()
                return DownloadResult(false, error = "SHA-256 verification failed — download rejected for safety")
            }

            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            onProgress?.invoke(100)
            DownloadResult(true, target)
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            DownloadResult(false, error = e.message ?: "Download error")
        }
    }

    fun canInstallPackages(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 26) context.packageManager.canRequestPackageInstalls() else true

    fun isDeviceOwner(context: Context): Boolean = runCatching {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
        dpm?.isDeviceOwnerApp(context.packageName) == true
    }.getOrDefault(false)

    // Official Android Enterprise PackageInstaller API: installs silently with zero tap ONLY when Device Owner is active
    fun installSilentlyIfDeviceOwner(context: Context, apkFile: File): Boolean {
        if (!isDeviceOwner(context) || !apkFile.isFile) return false
        return runCatching {
            val pi = context.packageManager.packageInstaller
            val params = android.content.pm.PackageInstaller.SessionParams(
                android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL
            ).apply {
                setAppPackageName(context.packageName)
                setSize(apkFile.length())
                if (Build.VERSION.SDK_INT >= 31) {
                    setRequireUserAction(android.content.pm.PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            val sessionId = pi.createSession(params)
            pi.openSession(sessionId).use { session ->
                session.openWrite("allioyth_ota.apk", 0, apkFile.length()).use { out ->
                    FileInputStream(apkFile).use { input ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    session.fsync(out)
                }
                val callbackIntent = Intent(context, com.allioyth.forward.receiver.BootReceiver::class.java).apply {
                    action = "com.allioyth.forward.ACTION_OTA_INSTALL_RESULT"
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val statusPi = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)
                session.commit(statusPi.intentSender)
            }
            true
        }.getOrDefault(false)
    }

    fun buildUnknownSourcesSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun launchInstaller(context: Context, apkFile: File): Boolean = runCatching {
        context.startActivity(buildInstallIntent(context, apkFile))
        true
    }.getOrDefault(false)

    fun postUpdateNotification(context: Context, manifest: UpdateManifest, downloadedApk: File?) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel(
                    UPDATE_CHANNEL_ID,
                    "Allioyth App Updates",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts when a new Allioyth update is ready to install"
                }
                nm.createNotificationChannel(ch)
            }

            val tapIntent = if (downloadedApk != null && downloadedApk.isFile && canInstallPackages(context)) {
                buildInstallIntent(context, downloadedApk)
            } else {
                Intent(context, MainActivity::class.java).apply {
                    putExtra("open_update_check", true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            }
            val pi = PendingIntent.getActivity(
                context,
                4102,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val title = if (downloadedApk != null) {
                "Allioyth v${manifest.versionName} Ready — Tap to Install"
            } else {
                "Allioyth v${manifest.versionName} Update Available"
            }
            val body = if (downloadedApk != null) {
                "Verified APK downloaded. Tap to update (all settings, PIN & Bot Token kept)."
            } else {
                manifest.changelog.ifBlank { "Tap to update Allioyth (keeps all settings & PIN)." }
            }

            val notif = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_allioyth)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            nm.notify(UPDATE_NOTIF_ID, notif)
        }
    }
}
