package com.allioyth.forward.engine

import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import java.util.concurrent.ConcurrentHashMap

data class PendingReplyAction(
    val pendingIntent: PendingIntent,
    val remoteInput: RemoteInput
)

data class ReplyTarget(
    val pkg: String,
    val appName: String,
    val senderLabel: String,
    val action: PendingReplyAction,
    val createdAtMs: Long = System.currentTimeMillis()
)

object ReplyRegistry {
    private const val MAX_ENTRIES = 40
    private val byTelegramMsgId = ConcurrentHashMap<Long, ReplyTarget>()

    @Volatile
    var latestTarget: ReplyTarget? = null
        private set

    fun register(telegramMessageId: Long, target: ReplyTarget) {
        if (telegramMessageId > 0L) {
            byTelegramMsgId[telegramMessageId] = target
            if (byTelegramMsgId.size > MAX_ENTRIES) {
                val oldestKey = byTelegramMsgId.entries.minByOrNull { it.value.createdAtMs }?.key
                if (oldestKey != null) byTelegramMsgId.remove(oldestKey)
            }
        }
        latestTarget = target
    }

    fun getByTelegramMessageId(messageId: Long): ReplyTarget? = byTelegramMsgId[messageId]

    fun sendReply(context: Context, action: PendingReplyAction, replyText: String): Boolean {
        val text = replyText.trim()
        if (text.isBlank()) return false
        return runCatching {
            val intent = Intent()
            val bundle = Bundle().apply {
                putCharSequence(action.remoteInput.resultKey, text)
            }
            RemoteInput.addResultsToIntent(arrayOf(action.remoteInput), intent, bundle)
            action.pendingIntent.send(context, 0, intent)
            true
        }.getOrDefault(false)
    }
}
