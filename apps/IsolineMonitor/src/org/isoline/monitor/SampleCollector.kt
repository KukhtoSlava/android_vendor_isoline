package org.isoline.monitor

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.IBinder
import android.os.IThermalService
import android.os.ServiceManager
import android.os.SystemClock
import android.os.Temperature
import android.provider.Settings
import android.util.Log
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.isoline.cpuload.CpuTimes
import org.isoline.cpuload.ICpuLoad

data class DeviceSample(
    val timeMs: Long,
    val elapsedMs: Long,
    val cpuTemperatureC: Double,
    val batteryTemperatureC: Double,
    val batteryLevelPercent: Int,
    /** Amperes reported by CURRENT_NOW: positive charging, negative discharging. */
    val batteryCurrentA: Double,
    val cpuLoadPercent: Double,
    val memoryUsedGb: Double,
    val memoryTotalGb: Double,
    val swapUsedGb: Double,
    val clusters: List<ClusterFrequency>,
)

object SampleCollector {
    fun collect(context: Context, persistCpuSnapshot: Boolean): DeviceSample {
        val memory = MemoryReader.read()
        val battery = BatteryReader.read(context)
        return DeviceSample(
            timeMs = System.currentTimeMillis(),
            elapsedMs = SystemClock.elapsedRealtime(),
            cpuTemperatureC = ThermalReader.readCpuTemperature(),
            batteryTemperatureC = battery.temperatureC,
            batteryLevelPercent = battery.levelPercent,
            batteryCurrentA = battery.currentA,
            cpuLoadPercent = CpuLoadReader.read(context, persistCpuSnapshot),
            memoryUsedGb = memory.usedGb,
            memoryTotalGb = memory.totalGb,
            swapUsedGb = memory.swapUsedGb,
            clusters = CpuFrequencyReader.read(),
        )
    }
}

private object ThermalReader {
    fun readCpuTemperature(): Double {
        return try {
            val service =
                IThermalService.Stub.asInterface(ServiceManager.getService(Context.THERMAL_SERVICE))
            if (service == null) {
                ReadFailures.logOnce("thermal_service", "Thermal service is unavailable")
                Double.NaN
            } else {
                val temperatures = service.currentTemperatures
                if (temperatures.isEmpty()) {
                    ReadFailures.logOnce(
                        "thermal_values",
                        "Thermal service returned no temperatures",
                    )
                }
                temperatures.maxForType(Temperature.TYPE_CPU)
                    ?: temperatures.maxForType(Temperature.TYPE_SKIN)
                    ?: Double.NaN
            }
        } catch (exception: Exception) {
            ReadFailures.logOnce("thermal", "Unable to read thermal service", exception)
            Double.NaN
        }
    }

    private fun Array<Temperature>.maxForType(type: Int): Double? =
        asSequence()
            .filter { it.type == type && it.value.isFinite() }
            .maxOfOrNull { it.value.toDouble() }
}

private object BatteryReader {
    fun read(context: Context): BatteryValues =
        try {
            val battery =
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (battery == null) {
                ReadFailures.logOnce("battery_intent", "Battery status is unavailable")
            }
            val tenthsCelsius =
                battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                    ?: Int.MIN_VALUE
            val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val levelPercent =
                if (level >= 0 && scale > 0) ((level * 100.0) / scale).toInt().coerceIn(0, 100)
                else -1
            val currentMicroamps =
                context
                    .getSystemService(BatteryManager::class.java)
                    .getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            BatteryValues(
                temperatureC =
                    if (tenthsCelsius == Int.MIN_VALUE) Double.NaN else tenthsCelsius / 10.0,
                levelPercent = levelPercent,
                currentA =
                    if (currentMicroamps == Int.MIN_VALUE) Double.NaN
                    else currentMicroamps / 1_000_000.0,
            )
        } catch (exception: Exception) {
            ReadFailures.logOnce("battery", "Unable to read battery state", exception)
            BatteryValues()
        }

    data class BatteryValues(
        val temperatureC: Double = Double.NaN,
        val levelPercent: Int = -1,
        val currentA: Double = Double.NaN,
    )
}

/**
 * CPU load from the isoline_cpuload service (step 11): this app (platform_app) may not read
 * /proc/stat, the service hands over the raw counters. Load is the share of non-idle ticks between
 * two readings; the previous reading is kept here, so the service stays stateless.
 * - Background samples ([persistSnapshot] = true) compare with the previous background sample, kept
 *   in SharedPreferences: the load is the average over the last ~5 awake minutes (the counters do
 *   not advance while the device is suspended).
 * - Live samples compare with the previous live sample in memory (about one second).
 */
private object CpuLoadReader {
    private const val SERVICE = "isoline.cpuload"
    private const val PREFERENCES = "sampler_state"
    private const val TOTAL_KEY = "cpu_total"
    private const val IDLE_KEY = "cpu_idle"
    private const val BOOT_KEY = "cpu_boot_count"
    private const val FIRST_READING_GAP_MS = 250L
    /** A live baseline older than this is from an earlier session, not "the last second". */
    private const val LIVE_BASELINE_MAX_AGE_MS = 5_000L

    private var lastLive: CpuTimes? = null
    private var lastLiveElapsedMs = 0L

    @Synchronized
    fun read(context: Context, persistSnapshot: Boolean): Double {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        // /proc/stat counters start from zero at boot: a baseline from another boot is useless.
        val bootCount =
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        var previous =
            if (persistSnapshot) {
                if (
                    preferences.contains(TOTAL_KEY) && preferences.getInt(BOOT_KEY, -2) == bootCount
                ) {
                    CpuTimes().apply {
                        totalTicks = preferences.getLong(TOTAL_KEY, 0L)
                        idleTicks = preferences.getLong(IDLE_KEY, 0L)
                    }
                } else {
                    null
                }
            } else {
                lastLive?.takeIf {
                    SystemClock.elapsedRealtime() - lastLiveElapsedMs <= LIVE_BASELINE_MAX_AGE_MS
                }
            }
        var current = fetch() ?: return Double.NaN
        if (previous == null || current.totalTicks <= previous.totalTicks) {
            // No usable previous reading (first call, another boot or a stale live session):
            // measure over a short gap instead.
            previous = current
            Thread.sleep(FIRST_READING_GAP_MS)
            current = fetch() ?: return Double.NaN
        }
        if (persistSnapshot) {
            preferences
                .edit()
                .putLong(TOTAL_KEY, current.totalTicks)
                .putLong(IDLE_KEY, current.idleTicks)
                .putInt(BOOT_KEY, bootCount)
                .apply()
        } else {
            lastLive = current
            lastLiveElapsedMs = SystemClock.elapsedRealtime()
        }
        val total = current.totalTicks - previous.totalTicks
        val idle = current.idleTicks - previous.idleTicks
        return if (total > 0L) 100.0 * (total - idle).coerceIn(0L, total) / total else Double.NaN
    }

    /**
     * Gets the lazy service and reads counters.
     *
     * Java ServiceManager.getService() only does a lookup (its proxy maps getService to
     * checkService), so it never starts a lazy service. waitForService() goes through the native
     * client, which asks servicemanager to start it; it blocks until the service is up, so it runs
     * on a helper thread with a timeout.
     */
    private fun fetch(): CpuTimes? =
        try {
            val binder = lookupService()
            if (binder == null) {
                ReadFailures.logOnce("cpuload_service", "$SERVICE is unavailable")
                null
            } else {
                ICpuLoad.Stub.asInterface(binder).cpuTimes
            }
        } catch (exception: Exception) {
            ReadFailures.logOnce("cpuload", "Unable to read CPU load", exception)
            null
        }

    /**
     * One lookup at a time: if the service never shows up, waitForService() blocks its thread
     * forever, so later calls wait on the same lookup instead of queueing new ones.
     */
    private fun lookupService(): IBinder? {
        val lookup = pendingLookup?.takeUnless { it.isDone } ?: startLookup()
        return lookup.get(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun startLookup(): Future<IBinder?> =
        lookupExecutor
            .submit<IBinder?> { ServiceManager.waitForService(SERVICE) }
            .also { pendingLookup = it }

    private const val START_TIMEOUT_MS = 2_000L
    private val lookupExecutor = Executors.newSingleThreadExecutor()
    private var pendingLookup: Future<IBinder?>? = null
}

private object MemoryReader {
    fun read(): MemoryValues =
        try {
            val values =
                File("/proc/meminfo").useLines { lines ->
                    lines
                        .mapNotNull { line ->
                            val parts = line.splitFields()
                            if (parts.size >= 2) parts[0].removeSuffix(":") to parts[1].toLong()
                            else null
                        }
                        .toMap()
                }
            val total = values["MemTotal"]?.toGb()
            val available = values["MemAvailable"]?.toGb()
            val swapTotal = values["SwapTotal"]?.toGb()
            val swapFree = values["SwapFree"]?.toGb()
            if (total == null || available == null || swapTotal == null || swapFree == null) {
                ReadFailures.logOnce("meminfo_fields", "Required /proc/meminfo fields are missing")
            }
            MemoryValues(
                usedGb = difference(total, available),
                totalGb = total ?: Double.NaN,
                swapUsedGb = difference(swapTotal, swapFree),
            )
        } catch (exception: Exception) {
            ReadFailures.logOnce("meminfo", "Unable to read /proc/meminfo", exception)
            MemoryValues()
        }

    private fun Long.toGb(): Double = this / (1024.0 * 1024.0)

    private fun difference(total: Double?, free: Double?): Double =
        if (total != null && free != null) (total - free).coerceAtLeast(0.0) else Double.NaN
}

private data class MemoryValues(
    val usedGb: Double = Double.NaN,
    val totalGb: Double = Double.NaN,
    val swapUsedGb: Double = Double.NaN,
)

private object CpuFrequencyReader {
    private val policyPattern = Regex("policy(\\d+)")

    fun read(): List<ClusterFrequency> {
        val root = File("/sys/devices/system/cpu/cpufreq")
        val policies =
            try {
                val directories = root.listFiles()
                if (directories == null) {
                    ReadFailures.logOnce("cpufreq_root", "CPU policy directory is unavailable")
                }
                directories
                    .orEmpty()
                    .mapNotNull { directory ->
                        val index =
                            policyPattern
                                .matchEntire(directory.name)
                                ?.groupValues
                                ?.get(1)
                                ?.toIntOrNull() ?: return@mapNotNull null
                        PolicyFrequency(
                            index = index,
                            coreCount = readCoreCount(File(directory, "related_cpus")),
                            currentKhz = readLong(File(directory, "scaling_cur_freq")),
                            maximumKhz = readLong(File(directory, "cpuinfo_max_freq")),
                        )
                    }
                    .sortedBy { it.index }
            } catch (exception: Exception) {
                ReadFailures.logOnce("cpufreq", "Unable to enumerate CPU policies", exception)
                emptyList()
            }
        return namePolicies(policies)
    }

    private fun namePolicies(policies: List<PolicyFrequency>): List<ClusterFrequency> {
        if (policies.isEmpty()) return emptyList()
        if (policies.size == 1) return listOf(policies[0].named(ClusterName.LITTLE))

        val oneCorePrime = policies.filter { it.coreCount == 1 }.maxByOrNull { it.index }
        val prime = if (policies.size >= 3) oneCorePrime ?: policies.last() else oneCorePrime
        val remaining = policies - listOfNotNull(prime)
        val little =
            remaining.maxWithOrNull(
                compareBy<PolicyFrequency> { it.coreCount }.thenBy { -it.index }
            )
        val big = (remaining - listOfNotNull(little)).maxByOrNull { it.index }
        // The storage/UI model has the three standard LITTLE/BIG/PRIME roles. On unusual
        // topologies, retain the policies that best match those roles by core count and order.
        return listOfNotNull(
            little?.named(ClusterName.LITTLE),
            big?.named(ClusterName.BIG),
            prime?.named(ClusterName.PRIME),
        )
    }

    private fun PolicyFrequency.named(name: ClusterName) =
        ClusterFrequency(name, coreCount, currentKhz, maximumKhz)

    private fun readCoreCount(file: File): Int {
        val cpus = readText(file)?.splitFields().orEmpty()
        return cpus.sumOf { token ->
            val bounds = token.split('-', limit = 2).mapNotNull(String::toIntOrNull)
            if (bounds.size == 2) (bounds[1] - bounds[0] + 1).coerceAtLeast(0) else 1
        }
    }

    private fun readLong(file: File): Long? {
        val text = readText(file) ?: return null
        return text.toLongOrNull()
            ?: run {
                ReadFailures.logOnce(file.path + ":format", "Invalid number in ${file.path}")
                null
            }
    }

    private fun readText(file: File): String? =
        try {
            file.readText().trim()
        } catch (exception: Exception) {
            ReadFailures.logOnce(file.path, "Unable to read ${file.path}", exception)
            null
        }

    private data class PolicyFrequency(
        val index: Int,
        val coreCount: Int,
        val currentKhz: Long?,
        val maximumKhz: Long?,
    )
}

object MonitorLog {
    const val TAG = "IsolineMonitor"

    fun stored(sample: DeviceSample) {
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "sample t=%d cpu=%.1fC batt=%.1fC load=%.1f%% mem=%.2f/%.2fGB swap=%.2fGB " +
                    "freq(P/B/L)=%s/%s/%skHz",
                sample.timeMs,
                sample.cpuTemperatureC,
                sample.batteryTemperatureC,
                sample.cpuLoadPercent,
                sample.memoryUsedGb,
                sample.memoryTotalGb,
                sample.swapUsedGb,
                sample.frequencyText(ClusterName.PRIME),
                sample.frequencyText(ClusterName.BIG),
                sample.frequencyText(ClusterName.LITTLE),
            ),
        )
    }

    fun connectionFailure(message: String, exception: Exception) {
        Log.w(TAG, message, exception)
    }

    private fun DeviceSample.frequencyText(name: ClusterName): String =
        clusters.firstOrNull { it.name == name }?.currentKhz?.toString() ?: "-"
}

private object ReadFailures {
    private val loggedKeys = ConcurrentHashMap.newKeySet<String>()

    fun logOnce(key: String, message: String, exception: Exception? = null) {
        if (!loggedKeys.add(key)) return
        if (exception != null) Log.w(MonitorLog.TAG, message, exception)
        else Log.w(MonitorLog.TAG, message)
    }
}

private fun String?.splitFields(): List<String> = this?.trim()?.split(Regex("\\s+")).orEmpty()
