package org.isoline.monitor

import android.content.Context
import android.util.Log
import java.io.Closeable
import java.util.concurrent.Executors

enum class HistoryRange(val hours: Int) {
    ONE_HOUR(1),
    THREE_HOURS(3),
    SIX_HOURS(6),
}

enum class ClusterName {
    PRIME,
    BIG,
    LITTLE,
}

data class ClusterFrequency(
    val name: ClusterName,
    val coreCount: Int,
    val currentKhz: Long?,
    val maximumKhz: Long?,
)

data class TemperaturePoint(val timeMs: Long, val temperatureC: Double)

data class MonitorSnapshot(
    val currentTemperatureC: Double = Double.NaN,
    val clusters: List<ClusterFrequency> = emptyList(),
    val history: List<TemperaturePoint> = emptyList(),
    val warningThresholdC: Int = MonitorPreferences.DEFAULT_WARNING_THRESHOLD_C,
    val loadedAtMs: Long = System.currentTimeMillis(),
)

/** Loads the persisted chart; current values arrive through [MonitorService]. */
class MonitorRepository(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val database = MonitorDatabase(appContext)
    private val executor = Executors.newSingleThreadExecutor()

    val warningThreshold: Int
        get() = MonitorPreferences.warningThreshold(MonitorPreferences.preferences(appContext))

    fun setWarningThreshold(thresholdC: Int) {
        require(thresholdC in MonitorPreferences.warningThresholdChoicesC)
        MonitorPreferences.preferences(appContext)
            .edit()
            .putInt(MonitorPreferences.WARNING_THRESHOLD_C, thresholdC)
            .apply()
    }

    fun refresh(onLoaded: (MonitorSnapshot) -> Unit) {
        executor.execute {
            val snapshot =
                try {
                    val now = System.currentTimeMillis()
                    val history = database.queryTemperatures(now - HISTORY_MS, now)
                    MonitorSnapshot(
                        history = history,
                        warningThresholdC = warningThreshold,
                        loadedAtMs = now,
                    )
                } catch (exception: Exception) {
                    Log.e(MonitorLog.TAG, "Unable to load monitor data", exception)
                    MonitorSnapshot()
                }
            onLoaded(snapshot)
        }
    }

    override fun close() {
        executor.shutdownNow()
        database.close()
    }

    private companion object {
        const val HISTORY_MS = 6L * 60L * 60L * 1_000L
    }
}
