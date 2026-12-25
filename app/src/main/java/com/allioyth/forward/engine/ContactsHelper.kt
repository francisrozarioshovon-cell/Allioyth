package com.allioyth.forward.engine

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.CallLog
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.io.File

data class RecentCallInfo(
    val number: String,
    val cachedName: String,
    val callType: Int,
    val dateMs: Long
)

object ContactsHelper {

    fun buildNumberCandidates(rawNumber: String): List<String> {
        val clean = CardFormatter.stripBidi(rawNumber)
        val digits = clean.filter { it.isDigit() }
        if (digits.length < 7) return emptyList()
        val out = LinkedHashSet<String>()
        out.add(clean)
        if (clean != digits) out.add(digits)
        // Bangladesh & common international variants (+8801... <-> 01...)
        if (digits.length == 11 && digits.startsWith("01")) {
            out.add("+88$digits")
            out.add("88$digits")
        } else if (digits.length == 13 && digits.startsWith("8801")) {
            out.add("+$digits")
            out.add("0${digits.substring(3)}")
        } else if (digits.length == 10 && digits.startsWith("1")) {
            out.add("0$digits")
            out.add("+880$digits")
        } else if (!clean.startsWith("+") && digits.length >= 11) {
            out.add("+$digits")
        }
        return out.toList()
    }

    private fun isValidContactName(name: String?): Boolean {
        val t = name?.let { CardFormatter.stripBidi(it) }.orEmpty()
        if (t.isBlank()) return false
        if (CardFormatter.isGenericOrUnknownSender(t)) return false
        if (CardFormatter.isPhoneLike(t)) return false
        return true
    }

    fun lookupContactName(context: Context, rawNumber: String): String? {
        val clean = CardFormatter.stripBidi(rawNumber)
        val digits = clean.filter { it.isDigit() }
        if (digits.length < 7) return null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }

        // 1. Fast indexed PhoneLookup across all synced accounts (including Google Contacts)
        for (cand in buildNumberCandidates(clean)) {
            val found = queryPhoneLookup(context, cand)
            if (isValidContactName(found)) return found!!.trim()
        }

        // 2. Fallback: exact last-10-digit scan across ContactsContract.CommonDataKinds.Phone
        //    Handles EMUI/OEM locale quirks & formatting differences in synced Google Contacts
        return queryPhoneTableLast10(context, digits)
    }

    private fun queryPhoneLookup(context: Context, candidate: String): String? = runCatching {
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(candidate)
        )
        context.contentResolver.query(
            uri,
            arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val n = cursor.getString(0)?.trim()
                if (isValidContactName(n)) return@use n
            }
            null
        }
    }.getOrNull()

    private fun queryPhoneTableLast10(context: Context, targetDigits: String): String? = runCatching {
        val key10 = if (targetDigits.length >= 10) targetDigits.takeLast(10) else targetDigits
        val tail4 = key10.takeLast(4)
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER
        )
        // Broad SQL pre-filter on last 4 digits (still catches formatted numbers like 01712-345678 if tail4 has no separators,
        // and falls back to full scan if needed)
        val selection = "${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER} LIKE ?"
        val args = arrayOf("%$tail4", "%$tail4")

        fun scan(sel: String?, selArgs: Array<String>?): String? {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                sel,
                selArgs,
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0)
                    if (!isValidContactName(name)) continue
                    val num1 = c.getString(1)?.filter { it.isDigit() }.orEmpty()
                    val num2 = c.getString(2)?.filter { it.isDigit() }.orEmpty()
                    val match1 = num1.length >= 7 && (num1 == targetDigits || (num1.length >= 10 && key10.length == 10 && num1.takeLast(10) == key10))
                    val match2 = num2.length >= 7 && (num2 == targetDigits || (num2.length >= 10 && key10.length == 10 && num2.takeLast(10) == key10))
                    if (match1 || match2) return name.trim()
                }
            }
            return null
        }

        scan(selection, args) ?: scan(null, null)
    }.getOrNull()

    fun lookupRecentCallLog(context: Context, maxAgeSec: Long = 35L): RecentCallInfo? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        return runCatching {
            val cutoff = System.currentTimeMillis() - (maxAgeSec * 1000L)
            val projection = arrayOf(
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE
            )
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                "${CallLog.Calls.DATE} >= ?",
                arrayOf(cutoff.toString()),
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                if (c.moveToFirst()) {
                    val num = CardFormatter.stripBidi(c.getString(0).orEmpty())
                    val name = CardFormatter.stripBidi(c.getString(1).orEmpty())
                    val type = c.getInt(2)
                    val date = c.getLong(3)
                    if (num.isNotBlank() && num.any { it.isDigit() }) {
                        RecentCallInfo(num, if (isValidContactName(name)) name else "", type, date)
                    } else null
                } else null
            }
        }.getOrNull()
    }

    fun lookupRecentCallsList(context: Context, limit: Int = 5): List<RecentCallInfo> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val out = mutableListOf<RecentCallInfo>()
        runCatching {
            val projection = arrayOf(
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE
            )
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val num = CardFormatter.stripBidi(c.getString(0).orEmpty())
                    val name = CardFormatter.stripBidi(c.getString(1).orEmpty())
                    val type = c.getInt(2)
                    val date = c.getLong(3)
                    out.add(RecentCallInfo(num, if (isValidContactName(name)) name else "", type, date))
                }
            }
        }
        return out
    }

    fun findLatestWhatsAppOpus(maxAgeSec: Long = 300L, excludePath: ((String) -> Boolean)? = null): File? {
        val root = Environment.getExternalStorageDirectory()
        val bases = listOf(
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes"),
            File(root, "WhatsApp/Media/WhatsApp Voice Notes"),
            File(root, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Voice Notes"),
            File(root, "WhatsApp Business/Media/WhatsApp Business Voice Notes"),
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Audio"),
            File(root, "WhatsApp/Media/WhatsApp Audio"),
            File(root, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Audio"),
            File(root, "WhatsApp Business/Media/WhatsApp Business Audio")
        )
        val audioExts = setOf("opus", "ogg", "m4a", "aac", "mp3", "amr")
        val nowMs = System.currentTimeMillis()
        var newest: File? = null
        var newestMod = 0L

        fun considerDir(dir: File) {
            val files = dir.listFiles { f ->
                f.isFile && f.length() in 100L..25_000_000L &&
                    f.extension.lowercase() in audioExts
            } ?: return
            for (f in files) {
                if (excludePath != null && excludePath(f.absolutePath)) continue
                val m = f.lastModified()
                if (m > newestMod && (maxAgeSec <= 0L || (nowMs - m) <= maxAgeSec * 1000L)) {
                    newestMod = m
                    newest = f
                }
            }
        }

        for (base in bases) {
            if (!base.isDirectory) continue
            considerDir(base)
            val allSubdirs = base.listFiles { f -> f.isDirectory && !f.name.equals("Sent", true) } ?: continue
            // Pick both newest by YYYYWW folder name AND newest by mtime (handles FUSE/sdcardfs mtime quirks + Private/)
            val byName = allSubdirs.sortedByDescending { it.name }.take(6)
            val byMod = allSubdirs.sortedByDescending { it.lastModified() }.take(6)
            val picked = LinkedHashSet<File>().apply {
                addAll(byName)
                addAll(byMod)
                allSubdirs.firstOrNull { it.name.equals("Private", true) }?.let { add(it) }
            }
            for (sd in picked) {
                considerDir(sd)
            }
        }
        return newest
    }

    fun lookupPhoneByName(context: Context, nameQuery: String): Pair<String, String>? {
        val q = nameQuery.trim()
        if (q.length < 2) return null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        return runCatching {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$q%"),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { c ->
                var exact: Pair<String, String>? = null
                var partial: Pair<String, String>? = null
                while (c.moveToNext()) {
                    val dn = CardFormatter.stripBidi(c.getString(0).orEmpty())
                    val num = CardFormatter.stripBidi(c.getString(1).orEmpty())
                    if (num.filter { it.isDigit() }.length < 7) continue
                    if (dn.equals(q, true)) {
                        exact = dn to num
                        break
                    }
                    if (partial == null) partial = dn to num
                }
                exact ?: partial
            }
        }.getOrNull()
    }

    fun findLatestWhatsAppPhoto(maxAgeSec: Long = 300L, excludePath: ((String) -> Boolean)? = null): File? {
        val root = Environment.getExternalStorageDirectory()
        val bases = listOf(
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images"),
            File(root, "WhatsApp/Media/WhatsApp Images"),
            File(root, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Images"),
            File(root, "WhatsApp Business/Media/WhatsApp Business Images")
        )
        return findNewestMediaInDirs(bases, setOf("jpg", "jpeg", "png", "webp", "heic"), maxAgeSec, 18_000_000L, excludePath)
    }

    fun findLatestWhatsAppDocument(maxAgeSec: Long = 300L, excludePath: ((String) -> Boolean)? = null): File? {
        val root = Environment.getExternalStorageDirectory()
        val bases = listOf(
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"),
            File(root, "WhatsApp/Media/WhatsApp Documents"),
            File(root, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Documents"),
            File(root, "WhatsApp Business/Media/WhatsApp Business Documents")
        )
        return findNewestMediaInDirs(
            bases,
            setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "zip", "rar"),
            maxAgeSec,
            20_000_000L,
            excludePath
        )
    }

    private fun findNewestMediaInDirs(
        bases: List<File>,
        exts: Set<String>,
        maxAgeSec: Long,
        maxBytes: Long,
        excludePath: ((String) -> Boolean)? = null
    ): File? {
        val nowMs = System.currentTimeMillis()
        var newest: File? = null
        var newestMod = 0L

        fun considerDir(dir: File) {
            val files = dir.listFiles { f ->
                f.isFile && f.length() in 128L..maxBytes &&
                    f.extension.lowercase() in exts
            } ?: return
            for (f in files) {
                if (excludePath != null && excludePath(f.absolutePath)) continue
                val m = f.lastModified()
                if (m > newestMod && (maxAgeSec <= 0L || (nowMs - m) <= maxAgeSec * 1000L)) {
                    newestMod = m
                    newest = f
                }
            }
        }

        for (base in bases) {
            if (!base.isDirectory) continue
            considerDir(base)
            // Also scan Private/ and non-Sent subfolders (WhatsApp uses Private/ when Media visibility is off)
            val subdirs = base.listFiles { f -> f.isDirectory && !f.name.equals("Sent", true) } ?: continue
            for (sd in subdirs) {
                considerDir(sd)
            }
        }
        return newest
    }

    // Tier 1 / Tier 3 helper: copy content:// URI (MessagingStyle.dataUri or MediaStore) to cache file
    data class CopiedMedia(val file: File, val uniqueKey: String, val displayName: String)

    fun copyContentUriToCache(
        context: Context,
        uri: Uri,
        prefix: String,
        fallbackExt: String,
        maxBytes: Long = 20_000_000L
    ): CopiedMedia? = runCatching {
        var displayName = ""
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) displayName = c.getString(0).orEmpty().trim()
            }
        }
        val cleanExt = displayName.substringAfterLast('.', "").lowercase()
            .takeIf { it.length in 2..5 && it.all { ch -> ch.isLetterOrDigit() } }
            ?: fallbackExt.trimStart('.')
        val safeName = if (displayName.isNotBlank() && displayName.contains('.')) {
            displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64)
        } else {
            "${prefix}_${System.currentTimeMillis()}.$cleanExt"
        }
        val outFile = File(context.cacheDir, "wa_tmp_${System.currentTimeMillis()}_$safeName")
        context.contentResolver.openInputStream(uri)?.use { input ->
            outFile.outputStream().use { output ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        outFile.delete()
                        return null
                    }
                    output.write(buf, 0, n)
                }
            }
        } ?: return null
        if (outFile.length() < 100L) {
            outFile.delete()
            return null
        }
        CopiedMedia(outFile, uri.toString(), displayName.ifBlank { safeName })
    }.getOrNull()

    fun findLatestWhatsAppViaMediaStore(
        context: Context,
        kind: String, // "photo" | "audio" | "doc"
        maxAgeSec: Long = 300L,
        excludeKey: ((String) -> Boolean)? = null
    ): CopiedMedia? = runCatching {
        val collection = when (kind) {
            "photo" -> android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            "audio" -> android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> android.provider.MediaStore.Files.getContentUri("external")
        }
        val hasRelPath = android.os.Build.VERSION.SDK_INT >= 29
        val pathCol = if (hasRelPath) android.provider.MediaStore.MediaColumns.RELATIVE_PATH else @Suppress("DEPRECATION") android.provider.MediaStore.MediaColumns.DATA
        val projection = arrayOf(
            android.provider.MediaStore.MediaColumns._ID,
            android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
            android.provider.MediaStore.MediaColumns.SIZE,
            android.provider.MediaStore.MediaColumns.DATE_ADDED,
            pathCol
        )
        val cutoffSec = (System.currentTimeMillis() / 1000L) - maxAgeSec
        val selection = "${android.provider.MediaStore.MediaColumns.DATE_ADDED} >= ?"
        val args = arrayOf(cutoffSec.toString())
        val sortOrder = "${android.provider.MediaStore.MediaColumns.DATE_ADDED} DESC"

        val validExts = when (kind) {
            "photo" -> setOf("jpg", "jpeg", "png", "webp", "heic")
            "audio" -> setOf("opus", "ogg", "m4a", "aac", "mp3", "amr")
            else -> setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "zip", "rar")
        }

        context.contentResolver.query(collection, projection, selection, args, sortOrder)?.use { c ->
            var checked = 0
            while (c.moveToNext() && checked < 30) {
                checked++
                val id = c.getLong(0)
                val name = c.getString(1).orEmpty()
                val size = c.getLong(2)
                val path = c.getString(4).orEmpty()
                if (size !in 100L..20_000_000L) continue
                if (!path.contains("WhatsApp", true)) continue
                if (path.contains("/Sent", true) || path.endsWith("Sent/", true)) continue
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext !in validExts) continue
                val itemUri = android.content.ContentUris.withAppendedId(collection, id)
                val key = "ms:$id:$name"
                if (excludeKey != null && excludeKey(key)) continue
                val copied = copyContentUriToCache(context, itemUri, "ms_$kind", ext)
                if (copied != null) return@use copied.copy(uniqueKey = key, displayName = name.ifBlank { copied.displayName })
            }
            null
        }
    }.getOrNull()

    // #17 Dual-SIM Carrier Badge
    fun getActiveSimBadge(context: Context): String {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return ""
        }
        return runCatching {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? android.telephony.SubscriptionManager
                ?: return ""
            @Suppress("MissingPermission")
            val list = sm.activeSubscriptionInfoList ?: return ""
            if (list.isEmpty()) return ""
            if (list.size == 1) {
                val carrier = list[0].carrierName?.toString()?.trim().orEmpty()
                if (carrier.isNotBlank()) "SIM ${list[0].simSlotIndex + 1} · $carrier" else ""
            } else {
                list.sortedBy { it.simSlotIndex }.joinToString(" / ") { info ->
                    val c = info.carrierName?.toString()?.trim().orEmpty().take(12).ifBlank { "SIM" }
                    "SIM${info.simSlotIndex + 1}·$c"
                }
            }
        }.getOrDefault("")
    }

    // #21 Storage & Old WhatsApp Media Cleaner (for 32 GB spare phones)
    data class StorageSummary(val freeMb: Long, val totalMb: Long)
    data class CleanupReport(val fileCount: Int, val totalBytes: Long)

    fun getStorageSummary(): StorageSummary = runCatching {
        val stat = android.os.StatFs(Environment.getDataDirectory().path)
        val freeMb = stat.availableBytes / (1024L * 1024L)
        val totalMb = stat.totalBytes / (1024L * 1024L)
        StorageSummary(freeMb, totalMb)
    }.getOrDefault(StorageSummary(0L, 0L))

    fun scanOrCleanOldWhatsAppMedia(olderThanDays: Int = 30, executeDelete: Boolean = false): CleanupReport {
        val root = Environment.getExternalStorageDirectory()
        val bases = listOf(
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes"),
            File(root, "WhatsApp/Media/WhatsApp Voice Notes"),
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images"),
            File(root, "WhatsApp/Media/WhatsApp Images"),
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"),
            File(root, "WhatsApp/Media/WhatsApp Documents")
        )
        val cutoffMs = System.currentTimeMillis() - (olderThanDays.coerceAtLeast(1) * 86_400_000L)
        var count = 0
        var bytes = 0L

        fun walk(dir: File, depth: Int) {
            if (!dir.isDirectory || depth > 2) return
            val children = dir.listFiles() ?: return
            for (f in children) {
                if (f.isDirectory) {
                    if (!f.name.equals("Sent", true) && !f.name.equals("Private", true)) {
                        walk(f, depth + 1)
                    }
                } else if (f.isFile && f.lastModified() < cutoffMs) {
                    val sz = f.length()
                    if (!executeDelete || f.delete()) {
                        count++
                        bytes += sz
                    }
                }
            }
        }

        for (b in bases) walk(b, 0)
        return CleanupReport(count, bytes)
    }
}
