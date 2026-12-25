package com.allioyth.forward.service

import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.allioyth.forward.AllioythApp
import java.util.concurrent.TimeUnit

class AllioythWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        val app = AllioythApp.instance
        val cfg = app.config
        val engine = app.engine

        if (!cfg.forwardingEnabled) return Result.success()

        // 1. Ensure Core Foreground Service is alive (EMUI / ColorOS kill recovery)
        if (!AllioythCoreService.isRunning) {
            runCatching { AllioythCoreService.start(applicationContext) }
            app.db.addLog("WARN", "Watchdog", "Restarted AllioythCoreService")
        }

        // 2. Request NotificationListenerService rebind if permission granted
        if (engine.isNotificationListenerEnabled()) {
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(applicationContext, AllioythNotificationListener::class.java)
                )
            }
        }

        // 3. Doze-safe catch-up for Daily Audit & Health Heartbeat + queue flush
        engine.runScheduledChecksCatchup()
        if (app.db.queueCount() > 0) {
            engine.flushQueue()
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "allioyth_watchdog_15m"

        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<AllioythWatchdogWorker>(15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}
