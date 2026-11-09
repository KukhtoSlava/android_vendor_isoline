package org.isoline.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import kotlin.math.roundToInt

object OverheatNotifier {
    const val ACTION_DISMISSED = "org.isoline.monitor.action.OVERHEAT_NOTIFICATION_DISMISSED"
    const val ACTION_OPEN = "org.isoline.monitor.action.OPEN_OVERHEAT_NOTIFICATION"

    private const val CHANNEL_ID = "overheating"
    private const val NOTIFICATION_ID = 1
    private const val REPEAT_INTERVAL_MS = 15L * 60L * 1_000L
    private const val HYSTERESIS_C = 3.0

    private var initialized = false
    private var lastAlertElapsedMs = 0L
    private var notificationVisible = false
    private var channelCreated = false
    private var permissionWarningLogged = false

    @Synchronized
    fun onSample(context: Context, cpuTemperatureC: Double) {
        val appContext = context.applicationContext
        val preferences = MonitorPreferences.preferences(appContext)
        ensureInitialized(appContext)

        if (!preferences.getBoolean(MonitorPreferences.WARN_OVERHEATING, false)) {
            cancelAndClear(appContext, "disabled")
            return
        }
        if (!cpuTemperatureC.isFinite()) return

        val thresholdC = MonitorPreferences.warningThreshold(preferences)
        if (cpuTemperatureC < thresholdC - HYSTERESIS_C) {
            cancelAndClear(appContext, "cooled")
            return
        }
        if (cpuTemperatureC < thresholdC) return

        if (
            appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            logPermissionMissing()
            return
        }

        val now = SystemClock.elapsedRealtime()
        val shouldAlert =
            lastAlertElapsedMs == 0L ||
                now < lastAlertElapsedMs ||
                now - lastAlertElapsedMs >= REPEAT_INTERVAL_MS
        if (shouldAlert) {
            if (!post(appContext, cpuTemperatureC, thresholdC, silent = false)) return
            lastAlertElapsedMs = now
            preferences
                .edit()
                .putLong(MonitorPreferences.LAST_OVERHEAT_ALERT_ELAPSED_MS, now)
                .apply()
            notificationVisible = true
            Log.i(
                MonitorLog.TAG,
                "overheat alert: ${cpuTemperatureC.roundToInt()}C threshold=${thresholdC}C",
            )
        } else if (notificationVisible) {
            if (!post(appContext, cpuTemperatureC, thresholdC, silent = true)) return
            Log.i(
                MonitorLog.TAG,
                "overheat update: ${cpuTemperatureC.roundToInt()}C threshold=${thresholdC}C",
            )
        }
    }

    @Synchronized
    fun onNotificationDismissed() {
        notificationVisible = false
    }

    @Synchronized
    fun onNotificationsDisabled(context: Context) {
        ensureInitialized(context.applicationContext)
        cancelAndClear(context.applicationContext, "disabled")
    }

    private fun ensureInitialized(context: Context) {
        if (initialized) return
        val preferences = MonitorPreferences.preferences(context)
        val bootCount =
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val storedBootCount =
            preferences.getInt(MonitorPreferences.OVERHEAT_ALERT_BOOT_COUNT, Int.MIN_VALUE)
        if (storedBootCount == bootCount) {
            lastAlertElapsedMs =
                preferences.getLong(MonitorPreferences.LAST_OVERHEAT_ALERT_ELAPSED_MS, 0L)
        } else {
            preferences
                .edit()
                .putInt(MonitorPreferences.OVERHEAT_ALERT_BOOT_COUNT, bootCount)
                .remove(MonitorPreferences.LAST_OVERHEAT_ALERT_ELAPSED_MS)
                .apply()
        }
        notificationVisible =
            try {
                notificationManager(context).activeNotifications.any {
                    it.id == NOTIFICATION_ID && it.tag == null
                }
            } catch (exception: RuntimeException) {
                Log.w(MonitorLog.TAG, "Unable to inspect overheating notification", exception)
                false
            }
        initialized = true
    }

    private fun post(
        context: Context,
        cpuTemperatureC: Double,
        thresholdC: Int,
        silent: Boolean,
    ): Boolean =
        try {
            ensureChannel(context)
            val temperatureC = cpuTemperatureC.roundToInt()
            val contentIntent =
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(ACTION_OPEN)
                        .setClass(context, MonitorActivity::class.java)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        ),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val deleteIntent =
                PendingIntent.getBroadcast(
                    context,
                    0,
                    Intent(ACTION_DISMISSED).setClass(context, MonitorReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val notification =
                Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_overheating)
                    .setContentTitle(context.getString(R.string.overheating_notification_title))
                    .setContentText(
                        context.getString(
                            R.string.overheating_notification_text,
                            temperatureC,
                            thresholdC,
                        )
                    )
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setContentIntent(contentIntent)
                    .setDeleteIntent(deleteIntent)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(silent)
                    .setSilent(silent)
                    .build()
            notificationManager(context).notify(NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            logPermissionMissing()
            false
        } catch (exception: RuntimeException) {
            Log.e(MonitorLog.TAG, "Unable to post overheating notification", exception)
            false
        }

    private fun ensureChannel(context: Context) {
        if (channelCreated) return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.overheating_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            )
        notificationManager(context).createNotificationChannel(channel)
        channelCreated = true
    }

    private fun cancelAndClear(context: Context, reason: String) {
        if (!notificationVisible && lastAlertElapsedMs == 0L) return
        try {
            notificationManager(context).cancel(NOTIFICATION_ID)
        } catch (exception: RuntimeException) {
            Log.e(MonitorLog.TAG, "Unable to cancel overheating notification", exception)
        }
        notificationVisible = false
        lastAlertElapsedMs = 0L
        MonitorPreferences.preferences(context)
            .edit()
            .remove(MonitorPreferences.LAST_OVERHEAT_ALERT_ELAPSED_MS)
            .apply()
        Log.i(MonitorLog.TAG, "overheat cancel: $reason")
    }

    private fun notificationManager(context: Context): NotificationManager =
        context.getSystemService(NotificationManager::class.java)

    private fun logPermissionMissing() {
        if (permissionWarningLogged) return
        permissionWarningLogged = true
        Log.w(MonitorLog.TAG, "overheat notification skipped: permission not granted")
    }
}
