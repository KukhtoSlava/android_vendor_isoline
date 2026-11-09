package org.isoline.monitor

import android.content.Context
import android.content.SharedPreferences

object MonitorPreferences {
    const val NAME = "monitor"
    const val WARN_OVERHEATING = "warn_overheating"
    const val WARNING_THRESHOLD_C = "warning_threshold_c"
    const val LAST_OVERHEAT_ALERT_ELAPSED_MS = "last_overheat_alert_elapsed_ms"
    const val OVERHEAT_ALERT_BOOT_COUNT = "overheat_alert_boot_count"

    const val DEFAULT_WARNING_THRESHOLD_C = 45
    val warningThresholdChoicesC = listOf(40, 45, 50, 55)

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun warningThreshold(preferences: SharedPreferences): Int {
        val stored = preferences.getInt(WARNING_THRESHOLD_C, DEFAULT_WARNING_THRESHOLD_C)
        return stored.takeIf { it in warningThresholdChoicesC } ?: DEFAULT_WARNING_THRESHOLD_C
    }
}
