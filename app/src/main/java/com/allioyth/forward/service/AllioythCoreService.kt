package com.allioyth.forward.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.allioyth.forward.AllioythApp
import com.allioyth.forward.R
import com.allioyth.forward.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class AllioythCoreService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val engine = AllioythApp.instance.engine
            when (intent?.action) {
                Intent.ACTION_POWER_CONNECTED -> engine.handlePowerConnected()
                Intent.ACTION_POWER_DISCONNECTED -> engine.handlePowerDisconnected()
                Intent.ACTION_BATTERY_CHANGED -> {
                    val lvl = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    val pct = if (lvl >= 0 && scale > 0) (lvl * 100) / scale else 100
                    val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                    val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
                    engine.checkBatteryMilestones(pct, plugged, tempTenths)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        startForeground(NOTIF_ID, buildForegroundNotif())
        registerPowerReceiver()
        registerNetworkFlushCallback()
        startTelegramPoller()
        startSchedulerLoop()
        AllioythApp.instance.engine.notifyIfJustUpdated()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        runCatching { unregisterReceiver(powerReceiver) }
        networkCallback?.let { cb ->
            runCatching {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb)
            }
        }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildForegroundNotif(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "Allioyth Background Bridge", NotificationManager.IMPORTANCE_MIN).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_allioyth)
            .setContentTitle("Allioyth Active")
            .setContentText("Telegram bridge & command hub running")
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun registerPowerReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(powerReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(powerReceiver, filter)
        }
    }

    private fun registerNetworkFlushCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch {
                    delay(2500L)
                    AllioythApp.instance.engine.flushQueue()
                    AllioythApp.instance.engine.checkUpdateInBackground()
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun startTelegramPoller() {
        scope.launch {
            var backoffMs = 2000L
            while (isActive) {
                val cfg = AllioythApp.instance.config
                val engine = AllioythApp.instance.engine
                if (!cfg.botPollerEnabled || !cfg.isConfigured()) {
                    delay(5000L)
                    continue
                }
                val res = engine.api.getUpdates(cfg.botToken, cfg.lastBotOffset)
                if (res.code == 200 && res.body.isNotBlank()) {
                    backoffMs = 2000L
                    runCatching {
                        val root = JSONObject(res.body)
                        if (root.optBoolean("ok", false)) {
                            val arr = root.optJSONArray("result")
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    val upd = arr.getJSONObject(i)
                                    val uid = upd.optLong("update_id", 0L)
                                    if (uid > 0L) cfg.lastBotOffset = uid + 1L
                                    processUpdate(upd, cfg.chatId)
                                }
                            }
                        }
                    }
                } else {
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                }
            }
        }
    }

    private fun processUpdate(upd: JSONObject, allowedChat: String) {
        val engine = AllioythApp.instance.engine
        val cfg = AllioythApp.instance.config

        val cq = upd.optJSONObject("callback_query")
        if (cq != null) {
            val cbMsg = cq.optJSONObject("message")
            val chatId = cbMsg?.optJSONObject("chat")?.optLong("id", 0L)?.toString().orEmpty()
            if (chatId != allowedChat) return
            val cqId = cq.optString("id", "")
            val cbMsgId = cbMsg?.optLong("message_id", 0L) ?: 0L
            if (cqId.isNotBlank()) {
                engine.api.postTelegram(cfg.botToken, "answerCallbackQuery", JSONObject().put("callback_query_id", cqId).toString())
            }
            dispatchTextCommand(cq.optString("data", ""), cbMsgId)
            return
        }

        val msg = upd.optJSONObject("message") ?: return
        val chatId = msg.optJSONObject("chat")?.optLong("id", 0L)?.toString().orEmpty()
        if (chatId != allowedChat) return
        val msgDate = msg.optLong("date", 0L)
        if ((System.currentTimeMillis() / 1000L) - msgDate > 180L) return

        val replyTo = msg.optJSONObject("reply_to_message")
        val replyToId = replyTo?.optLong("message_id", 0L) ?: 0L

        // #4 Voice-to-Text Swipe Reply: user replied to a card with a Telegram voice note
        val voice = msg.optJSONObject("voice")
        if (voice != null && replyToId > 0L) {
            val fileId = voice.optString("file_id", "")
            if (fileId.isNotBlank()) {
                engine.handleTelegramVoiceReply(replyToId, fileId)
                return
            }
        }

        val text = msg.optString("text", "").trim()
        if (text.isBlank()) return

        // 2-Way Text Reply: if user swiped-to-reply to a forwarded Telegram message (not a /command)
        if (replyToId > 0L && !text.startsWith("/")) {
            engine.handleTelegramReplyToMessage(replyToId, text)
            return
        }

        dispatchTextCommand(text, 0L)
    }

    private fun dispatchTextCommand(rawText: String, sourceMessageId: Long) {
        val parts = rawText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (parts.isEmpty()) return
        var cmd = parts[0].lowercase().removePrefix("/")
        if ('@' in cmd) cmd = cmd.substringBefore('@')
        val arg = if (parts.size > 1) parts.drop(1).joinToString(" ") else ""
        AllioythApp.instance.engine.handleBotCommand(cmd, arg, sourceMessageId)
    }

    private fun startSchedulerLoop() {
        scope.launch {
            while (isActive) {
                AllioythApp.instance.engine.runScheduledChecksCatchup()
                delay(60_000L)
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "allioyth_fgs"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, AllioythCoreService::class.java)
            context.startForegroundService(intent)
        }
    }
}
