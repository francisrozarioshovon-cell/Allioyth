package com.allioyth.forward.service

import android.app.Notification
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.allioyth.forward.AllioythApp
import com.allioyth.forward.engine.CardFormatter
import com.allioyth.forward.engine.NotificationMediaHint
import com.allioyth.forward.engine.PendingReplyAction

class AllioythNotificationListener : NotificationListenerService() {

    private data class ExtractedNotif(
        val title: String,
        val body: String,
        val mediaHint: NotificationMediaHint? = null
    )

    private fun appLabel(pkg: String): String = runCatching {
        val ai = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(ai).toString()
    }.getOrDefault(pkg)

    private fun extractReplyAction(n: Notification): PendingReplyAction? {
        val actions = n.actions ?: return null
        for (act in actions) {
            val pi = act.actionIntent ?: continue
            val ri = act.remoteInputs?.firstOrNull() ?: continue
            return PendingReplyAction(pi, ri)
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun extractBigPicture(n: Notification): Bitmap? = runCatching {
        val extras = n.extras ?: return null
        if (Build.VERSION.SDK_INT >= 33) {
            extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java)
        } else {
            extras.getParcelable(Notification.EXTRA_PICTURE) as? Bitmap
        }
    }.getOrNull()

    private fun extractNotif(n: Notification): ExtractedNotif {
        val extras = n.extras ?: return ExtractedNotif("", "")
        val convTitle = CardFormatter.stripBidi(
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString().orEmpty()
        )
        val rawTitle = CardFormatter.stripBidi(
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        )
        val subText = CardFormatter.stripBidi(
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        )

        var msgSender = ""
        var msgText = ""
        var dataMime = ""
        var dataUri: Uri? = null
        runCatching {
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
            val lastMsg = style?.messages?.lastOrNull()
            if (lastMsg != null) {
                msgSender = CardFormatter.stripBidi(lastMsg.person?.name?.toString().orEmpty())
                msgText = CardFormatter.stripBidi(lastMsg.text?.toString().orEmpty())
                dataMime = lastMsg.dataMimeType?.trim().orEmpty()
                dataUri = lastMsg.dataUri
            }
        }

        val bigPicture = extractBigPicture(n)
        if (dataMime.isBlank() && bigPicture != null) {
            dataMime = "image/jpeg"
        }

        val title = when {
            convTitle.isNotBlank() && msgSender.isNotBlank() &&
                !convTitle.equals(msgSender, true) && !convTitle.contains(msgSender, true) ->
                "$convTitle: $msgSender"
            convTitle.isNotBlank() && !CardFormatter.isGenericOrUnknownSender(convTitle) -> convTitle
            rawTitle.isNotBlank() && !CardFormatter.isGenericOrUnknownSender(rawTitle) -> rawTitle
            msgSender.isNotBlank() -> msgSender
            convTitle.isNotBlank() -> convTitle
            rawTitle.isNotBlank() -> rawTitle
            subText.isNotBlank() -> subText
            else -> ""
        }

        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

        // Prefer MessagingStyle's exact latest message over EXTRA_TEXT/EXTRA_BIG_TEXT (which often show "2 new messages" or stale older lines!)
        val rawBody = when {
            msgText.isNotBlank() -> msgText
            !bigText.isNullOrBlank() -> bigText
            !text.isNullOrBlank() -> text
            dataMime.startsWith("image/", true) -> "📷 Photo"
            dataMime.startsWith("audio/", true) -> "🎤 Voice message"
            dataMime.contains("pdf", true) || dataMime.startsWith("application/", true) -> "📄 Document"
            else -> ""
        }
        val body = CardFormatter.stripBidi(rawBody)
        val hint = if (dataMime.isNotBlank() || dataUri != null || bigPicture != null) {
            NotificationMediaHint(dataMime, dataUri, bigPicture)
        } else null
        return ExtractedNotif(title, body, hint)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        val n = sbn.notification ?: return
        // Native Android group summary suppression (stops "5 new messages from 2 chats" cleanly)
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extracted = extractNotif(n)
        if (extracted.body.isBlank() && extracted.title.isBlank()) return

        val isOngoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0 || sbn.isOngoing
        val replyAction = extractReplyAction(n)
        AllioythApp.instance.engine.handleNotification(
            pkg = pkg,
            appName = appLabel(pkg),
            title = extracted.title,
            body = extracted.body,
            isOngoing = isOngoing,
            replyAction = replyAction,
            mediaHint = extracted.mediaHint
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val extracted = extractNotif(n)
        if (extracted.title.isNotBlank()) {
            AllioythApp.instance.engine.handleVoipEnded(pkg, appLabel(pkg), extracted.title)
        }
    }
}

