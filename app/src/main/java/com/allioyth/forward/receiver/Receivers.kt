package com.allioyth.forward.receiver

import android.app.admin.DeviceAdminReceiver
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import com.allioyth.forward.AllioythApp
import com.allioyth.forward.service.AllioythCoreService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        com.allioyth.forward.service.AllioythWatchdogWorker.schedule(context)
        if (AllioythApp.instance.config.forwardingEnabled) {
            AllioythCoreService.start(context)
        }
    }
}

class CallStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.trim()

        val engine = AllioythApp.instance.engine
        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                wasRinging = true
                wasOffhook = false
                if (!number.isNullOrBlank()) {
                    lastNumber = number
                    engine.hintDialerNumber(number)
                }
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (!number.isNullOrBlank()) {
                    lastNumber = number
                    engine.hintDialerNumber(number)
                }
                if (!wasOffhook) {
                    wasOffhook = true
                    engine.handleSimCallActive(lastNumber)
                } else if (!number.isNullOrBlank()) {
                    // Second Android 9+ PHONE_STATE broadcast carrying the delayed phone number
                    engine.updateActiveSimCallNumber(number)
                }
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                if (!number.isNullOrBlank()) lastNumber = number
                val finalNum = lastNumber
                val endedActive = wasOffhook
                val endedMissed = !wasOffhook && wasRinging
                wasRinging = false
                wasOffhook = false
                lastNumber = null

                if (endedActive) {
                    engine.handleSimCallEnded(finalNum)
                } else if (endedMissed) {
                    engine.handleSimCallMissed(finalNum)
                }
            }
        }
    }

    companion object {
        @Volatile private var wasRinging = false
        @Volatile private var wasOffhook = false
        @Volatile private var lastNumber: String? = null
    }
}

class AllioythDeviceAdmin : DeviceAdminReceiver()


