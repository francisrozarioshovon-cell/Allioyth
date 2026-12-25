package com.allioyth.forward.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class QueueEntry(val id: Long, val method: String, val payloadJson: String, val createdAt: Long)
data class TcCacheEntry(val key10: String, val digits: String, val name: String, val carrier: String, val spamScore: Int, val updatedAt: Long)
data class ThreadEntry(val tkey: String, val messageId: Long, val updatedAt: Long, val msgCount: Int, val accHtml: String)
data class LogEntry(val id: Long, val level: String, val category: String, val summary: String, val createdAt: Long)
data class DailyStatsSummary(
    val forwarded: Int,
    val merged: Int,
    val calls: Int,
    val queued: Int,
    val blocked: Int,
    val topBlocked: String
)

class AllioythDb(context: Context) : SQLiteOpenHelper(context, "allioyth.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE queue (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                method TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE dead_letter (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                http_code INTEGER NOT NULL,
                payload_json TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE tc_cache (
                key10 TEXT PRIMARY KEY,
                digits TEXT NOT NULL,
                name TEXT NOT NULL,
                carrier TEXT NOT NULL,
                spam_score INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE threads (
                tkey TEXT PRIMARY KEY,
                message_id INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                msg_count INTEGER NOT NULL,
                acc_html TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE dedup (
                khash TEXT PRIMARY KEY,
                created_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE repeat_guard (
                bhash TEXT PRIMARY KEY,
                created_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE voice_seen (
                path TEXT PRIMARY KEY,
                created_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE stats (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                day TEXT NOT NULL,
                reason TEXT NOT NULL,
                app TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                level TEXT NOT NULL,
                category TEXT NOT NULL,
                summary TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
        """)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun todayStr(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    // --- Queue & Dead-Letter ---
    @Synchronized
    fun enqueue(method: String, payloadJson: String) {
        val now = System.currentTimeMillis() / 1000L
        writableDatabase.insert("queue", null, ContentValues().apply {
            put("method", method)
            put("payload_json", payloadJson)
            put("created_at", now)
        })
        // Keep newest 50 items max
        writableDatabase.execSQL(
            "DELETE FROM queue WHERE id NOT IN (SELECT id FROM queue ORDER BY id DESC LIMIT 50)"
        )
        recordStat("queued", "")
    }

    @Synchronized
    fun peekQueue(): QueueEntry? {
        readableDatabase.rawQuery("SELECT id, method, payload_json, created_at FROM queue ORDER BY id ASC LIMIT 1", null).use { c ->
            return if (c.moveToFirst()) {
                QueueEntry(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))
            } else null
        }
    }

    @Synchronized
    fun deleteQueueItem(id: Long) {
        writableDatabase.delete("queue", "id=?", arrayOf(id.toString()))
    }

    @Synchronized
    fun deadLetterItem(entry: QueueEntry, httpCode: Int) {
        val now = System.currentTimeMillis() / 1000L
        writableDatabase.insert("dead_letter", null, ContentValues().apply {
            put("http_code", httpCode)
            put("payload_json", entry.payloadJson)
            put("created_at", now)
        })
        writableDatabase.execSQL(
            "DELETE FROM dead_letter WHERE id NOT IN (SELECT id FROM dead_letter ORDER BY id DESC LIMIT 30)"
        )
        deleteQueueItem(entry.id)
        recordStat("dead_letter", "HTTP_$httpCode")
    }

    @Synchronized
    fun clearDeadLetters() {
        writableDatabase.delete("dead_letter", null, null)
    }

    @Synchronized
    fun queueCount(): Int = countTable("queue")

    @Synchronized
    fun deadLetterCount(): Int = countTable("dead_letter")

    @Synchronized
    fun tcCacheValidCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM tc_cache WHERE name != 'NOTFOUND'", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private fun countTable(table: String): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    // --- Truecaller Cache (30d hit / 24h miss) ---
    @Synchronized
    fun getTcCache(digits: String): TcCacheEntry? {
        val k10 = if (digits.length >= 10) digits.takeLast(10) else digits
        val now = System.currentTimeMillis() / 1000L
        readableDatabase.rawQuery(
            "SELECT key10, digits, name, carrier, spam_score, updated_at FROM tc_cache WHERE key10=? OR digits=? LIMIT 1",
            arrayOf(k10, digits)
        ).use { c ->
            if (!c.moveToFirst()) return null
            val entry = TcCacheEntry(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4), c.getLong(5))
            val age = now - entry.updatedAt
            val valid = if (entry.name == "NOTFOUND") age < 86_400L else age < 2_592_000L
            return if (valid) entry else null
        }
    }

    @Synchronized
    fun putTcCache(digits: String, name: String, carrier: String, spamScore: Int) {
        val k10 = if (digits.length >= 10) digits.takeLast(10) else digits
        val now = System.currentTimeMillis() / 1000L
        writableDatabase.insertWithOnConflict("tc_cache", null, ContentValues().apply {
            put("key10", k10)
            put("digits", digits)
            put("name", name.ifBlank { "NOTFOUND" })
            put("carrier", carrier)
            put("spam_score", spamScore)
            put("updated_at", now)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // --- Burst Grouping Threads ---
    @Synchronized
    fun getActiveThread(tkey: String, maxAgeSec: Long = 90L): ThreadEntry? {
        val now = System.currentTimeMillis() / 1000L
        readableDatabase.rawQuery(
            "SELECT tkey, message_id, updated_at, msg_count, acc_html FROM threads WHERE tkey=?",
            arrayOf(tkey)
        ).use { c ->
            if (!c.moveToFirst()) return null
            val entry = ThreadEntry(c.getString(0), c.getLong(1), c.getLong(2), c.getInt(3), c.getString(4))
            return if ((now - entry.updatedAt) <= maxAgeSec && entry.msgCount < 8) entry else null
        }
    }

    @Synchronized
    fun upsertThread(tkey: String, messageId: Long, msgCount: Int, accHtml: String) {
        val now = System.currentTimeMillis() / 1000L
        writableDatabase.delete("threads", "updated_at < ?", arrayOf((now - 180L).toString()))
        writableDatabase.insertWithOnConflict("threads", null, ContentValues().apply {
            put("tkey", tkey)
            put("message_id", messageId)
            put("updated_at", now)
            put("msg_count", msgCount)
            put("acc_html", accHtml)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // --- Dedup, Repeat & Voice Seen ---
    @Synchronized
    fun isDuplicateAndMark(khash: String, windowSec: Long = 60L): Boolean {
        val now = System.currentTimeMillis() / 1000L
        writableDatabase.delete("dedup", "created_at < ?", arrayOf((now - 120L).toString()))
        readableDatabase.rawQuery("SELECT created_at FROM dedup WHERE khash=?", arrayOf(khash)).use { c ->
            if (c.moveToFirst() && (now - c.getLong(0)) < windowSec) return true
        }
        writableDatabase.insertWithOnConflict("dedup", null, ContentValues().apply {
            put("khash", khash); put("created_at", now)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        return false
    }

    @Synchronized
    fun isRepeatedSpamAndMark(bhash: String, windowSec: Long = 900L): Boolean {
        val now = System.currentTimeMillis() / 1000L
        writableDatabase.delete("repeat_guard", "created_at < ?", arrayOf((now - windowSec).toString()))
        readableDatabase.rawQuery("SELECT created_at FROM repeat_guard WHERE bhash=?", arrayOf(bhash)).use { c ->
            if (c.moveToFirst() && (now - c.getLong(0)) < windowSec) return true
        }
        writableDatabase.insertWithOnConflict("repeat_guard", null, ContentValues().apply {
            put("bhash", bhash); put("created_at", now)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        return false
    }

    @Synchronized
    fun isVoiceSeen(path: String): Boolean {
        readableDatabase.rawQuery("SELECT path FROM voice_seen WHERE path=?", arrayOf(path)).use { c ->
            return c.moveToFirst()
        }
    }

    @Synchronized
    fun isVoiceSeenAndMark(path: String): Boolean {
        val now = System.currentTimeMillis() / 1000L
        readableDatabase.rawQuery("SELECT path FROM voice_seen WHERE path=?", arrayOf(path)).use { c ->
            if (c.moveToFirst()) return true
        }
        writableDatabase.insertWithOnConflict("voice_seen", null, ContentValues().apply {
            put("path", path); put("created_at", now)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        writableDatabase.execSQL(
            "DELETE FROM voice_seen WHERE path NOT IN (SELECT path FROM voice_seen ORDER BY created_at DESC LIMIT 80)"
        )
        return false
    }

    // --- Stats & Logs ---
    @Synchronized
    fun recordStat(reason: String, app: String) {
        val now = System.currentTimeMillis() / 1000L
        writableDatabase.insert("stats", null, ContentValues().apply {
            put("day", todayStr())
            put("reason", reason)
            put("app", app.take(40))
            put("created_at", now)
        })
    }

    @Synchronized
    fun getTodayStats(): DailyStatsSummary {
        val day = todayStr()
        val counts = mutableMapOf<String, Int>()
        val dropApps = mutableMapOf<String, Int>()
        readableDatabase.rawQuery("SELECT reason, app FROM stats WHERE day=?", arrayOf(day)).use { c ->
            while (c.moveToNext()) {
                val r = c.getString(0)
                val a = c.getString(1)
                counts[r] = (counts[r] ?: 0) + 1
                if (r.startsWith("drop_") && a.isNotBlank()) {
                    dropApps[a] = (dropApps[a] ?: 0) + 1
                }
            }
        }
        val sent = counts["sent_live"] ?: 0
        val merged = counts["edited_live"] ?: 0
        val calls = counts["call_event"] ?: 0
        val queued = counts["queued"] ?: 0
        val blocked = counts.filterKeys { it.startsWith("drop_") }.values.sum()
        val top = dropApps.entries.sortedByDescending { it.value }.take(4)
            .joinToString(", ") { "${it.key} (${it.value})" }.ifBlank { "None" }
        return DailyStatsSummary(sent + merged + calls, merged, calls, queued, blocked, top)
    }

    @Synchronized
    fun clearStats() {
        writableDatabase.delete("stats", null, null)
    }

    @Synchronized
    fun addLog(level: String, category: String, summary: String) {
        val now = System.currentTimeMillis()
        writableDatabase.insert("logs", null, ContentValues().apply {
            put("level", level)
            put("category", category)
            put("summary", summary.take(220))
            put("created_at", now)
        })
        writableDatabase.execSQL(
            "DELETE FROM logs WHERE id NOT IN (SELECT id FROM logs ORDER BY id DESC LIMIT 200)"
        )
    }

    @Synchronized
    fun getRecentLogs(filterLevel: String? = null, limit: Int = 60): List<LogEntry> {
        val out = mutableListOf<LogEntry>()
        val sql = if (filterLevel.isNullOrBlank() || filterLevel == "ALL") {
            "SELECT id, level, category, summary, created_at FROM logs ORDER BY id DESC LIMIT $limit"
        } else {
            "SELECT id, level, category, summary, created_at FROM logs WHERE level=? ORDER BY id DESC LIMIT $limit"
        }
        val args = if (filterLevel.isNullOrBlank() || filterLevel == "ALL") null else arrayOf(filterLevel)
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out.add(LogEntry(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4)))
            }
        }
        return out
    }
}
