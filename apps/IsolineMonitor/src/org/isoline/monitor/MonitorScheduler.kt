package org.isoline.monitor

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

class MonitorApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Only arm a missing alarm: re-arming here would push the next sample back every time
        // the process starts (e.g. when the monitor screen is opened).
        MonitorScheduler.scheduleIfMissing(this)
    }
}

class MonitorReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            // After boot (first unlock) take a sample right away; it re-arms the alarm.
            Intent.ACTION_BOOT_COMPLETED,
            MonitorScheduler.ACTION_SAMPLE,
            MonitorScheduler.ACTION_SAMPLE_NOW -> collectAsync(context)
            Intent.ACTION_MY_PACKAGE_REPLACED -> MonitorScheduler.schedule(context)
            OverheatNotifier.ACTION_DISMISSED -> OverheatNotifier.onNotificationDismissed()
        }
    }

    private fun collectAsync(context: Context) {
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        Thread(
                {
                    try {
                        val sample = SampleCollector.collect(appContext, persistCpuSnapshot = true)
                        OverheatNotifier.onSample(appContext, sample.cpuTemperatureC)
                        val database = MonitorDatabase(appContext)
                        try {
                            database.insert(sample)
                            MonitorLog.stored(sample)
                        } finally {
                            database.close()
                        }
                    } catch (exception: Exception) {
                        Log.e(MonitorLog.TAG, "Sample collection failed", exception)
                    } finally {
                        MonitorScheduler.schedule(appContext)
                        pendingResult.finish()
                    }
                },
                "IsolineMonitorSampler",
            )
            .start()
    }
}

object MonitorScheduler {
    const val ACTION_SAMPLE = "org.isoline.monitor.action.SAMPLE"
    const val ACTION_SAMPLE_NOW = "org.isoline.monitor.action.SAMPLE_NOW"

    private const val INTERVAL_MS = 5L * 60L * 1_000L
    private const val WINDOW_MS = 60L * 1_000L

    fun scheduleIfMissing(context: Context) {
        val existing =
            PendingIntent.getBroadcast(
                context,
                0,
                sampleIntent(context),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )
        if (existing == null) schedule(context)
    }

    fun schedule(context: Context) {
        val now = SystemClock.elapsedRealtime()
        val next = now + INTERVAL_MS
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        alarmManager.setWindow(AlarmManager.ELAPSED_REALTIME, next, WINDOW_MS, alarmIntent(context))
        Log.i(MonitorLog.TAG, "next alarm in ${(next - now) / 1_000L}s")
    }

    private fun sampleIntent(context: Context) =
        Intent(ACTION_SAMPLE).apply {
            component = ComponentName(context, MonitorReceiver::class.java)
        }

    private fun alarmIntent(context: Context): PendingIntent {
        return PendingIntent.getBroadcast(
            context,
            0,
            sampleIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
