package org.isoline.monitor

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

class MonitorActivity : ComponentActivity() {
    private lateinit var repository: MonitorRepository
    private val snapshot = mutableStateOf(MonitorSnapshot())
    private val mainHandler = Handler(Looper.getMainLooper())
    private var monitorService: IIsolineMonitor? = null
    private var bound = false
    private var resumed = false

    private val listener =
        object : IIsolineMonitorListener.Stub() {
            override fun onSample(sample: MonitorSample) {
                mainHandler.post {
                    if (resumed) {
                        snapshot.value =
                            snapshot.value.copy(
                                currentTemperatureC = sample.cpuTemperatureC.toDouble(),
                                clusters = sample.toClusters(),
                            )
                    }
                }
            }
        }

    private val serviceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                monitorService = IIsolineMonitor.Stub.asInterface(binder)
                try {
                    monitorService?.registerListener(listener)
                } catch (exception: Exception) {
                    MonitorLog.connectionFailure("Unable to register activity listener", exception)
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                monitorService = null
            }
        }

    private val historyRefresh =
        object : Runnable {
            override fun run() {
                refreshHistory()
                if (resumed) mainHandler.postDelayed(this, HISTORY_REFRESH_MS)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == OverheatNotifier.ACTION_OPEN) {
            OverheatNotifier.onNotificationDismissed()
        }
        repository = MonitorRepository(this)
        snapshot.value = MonitorSnapshot(warningThresholdC = repository.warningThreshold)
        refreshHistory()
        enableEdgeToEdge()
        setContent {
            MonitorTheme {
                // Surface provides onBackground as the content color for the top bar.
                Surface(color = MaterialTheme.colorScheme.background) {
                    MonitorScreen(
                        snapshot = snapshot.value,
                        onWarningThresholdSelected = ::setWarningThreshold,
                        onBack = ::finish,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        bindMonitor()
        mainHandler.removeCallbacks(historyRefresh)
        mainHandler.postDelayed(historyRefresh, HISTORY_REFRESH_MS)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == OverheatNotifier.ACTION_OPEN) {
            OverheatNotifier.onNotificationDismissed()
        }
    }

    override fun onPause() {
        resumed = false
        mainHandler.removeCallbacks(historyRefresh)
        unbindMonitor()
        super.onPause()
    }

    override fun onDestroy() {
        repository.close()
        super.onDestroy()
    }

    private fun bindMonitor() {
        if (bound) return
        val intent =
            Intent(ACTION_BIND_MONITOR)
                .setComponent(ComponentName(this, MonitorService::class.java))
        bound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun unbindMonitor() {
        if (!bound) return
        try {
            monitorService?.unregisterListener(listener)
        } catch (exception: Exception) {
            MonitorLog.connectionFailure("Unable to unregister activity listener", exception)
        }
        unbindService(serviceConnection)
        monitorService = null
        bound = false
    }

    private fun refreshHistory() {
        repository.refresh { loaded ->
            if (!isDestroyed) {
                runOnUiThread {
                    snapshot.value =
                        loaded.copy(
                            currentTemperatureC = snapshot.value.currentTemperatureC,
                            clusters = snapshot.value.clusters,
                            warningThresholdC = snapshot.value.warningThresholdC,
                        )
                }
            }
        }
    }

    private fun setWarningThreshold(thresholdC: Int) {
        repository.setWarningThreshold(thresholdC)
        snapshot.value = snapshot.value.copy(warningThresholdC = thresholdC)
    }

    private fun MonitorSample.toClusters(): List<ClusterFrequency> =
        listOfNotNull(
            cluster(ClusterName.PRIME, primeKhz, primeMaxKhz),
            cluster(ClusterName.BIG, bigKhz, bigMaxKhz),
            cluster(ClusterName.LITTLE, littleKhz, littleMaxKhz),
        )

    private fun cluster(name: ClusterName, currentKhz: Long, maximumKhz: Long) =
        if (currentKhz >= 0L || maximumKhz >= 0L) {
            ClusterFrequency(
                name = name,
                coreCount = -1,
                currentKhz = currentKhz.takeIf { it >= 0L },
                maximumKhz = maximumKhz.takeIf { it >= 0L },
            )
        } else {
            null
        }
}

@Composable
private fun MonitorTheme(content: @Composable () -> Unit) {
    val darkTheme = isSystemInDarkTheme()
    val context = LocalContext.current
    val view = LocalView.current
    val colorScheme =
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)

    SideEffect {
        val controller =
            WindowCompat.getInsetsController((context as ComponentActivity).window, view)
        controller.isAppearanceLightStatusBars = !darkTheme
        controller.isAppearanceLightNavigationBars = !darkTheme
    }
    MaterialTheme(colorScheme = colorScheme, content = content)
}

@Composable
private fun MonitorScreen(
    snapshot: MonitorSnapshot,
    onWarningThresholdSelected: (Int) -> Unit,
    onBack: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 8.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.navigate_up),
                )
            }
            Text(
                text = stringResource(R.string.device_monitor_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier =
                Modifier.fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            TemperatureCard(snapshot)
            FrequencyCard(snapshot.clusters)
            OverheatingCard(
                warningThresholdC = snapshot.warningThresholdC,
                onWarningThresholdSelected = onWarningThresholdSelected,
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun TemperatureCard(snapshot: MonitorSnapshot) {
    var selectedRange by rememberSaveable { mutableStateOf(HistoryRange.ONE_HOUR) }
    val rangeStart = snapshot.loadedAtMs - selectedRange.hours * HOUR_MS
    val values =
        remember(selectedRange, snapshot) {
            snapshot.history.filter { it.timeMs >= rangeStart && it.timeMs <= snapshot.loadedAtMs }
        }
    val temperatures = values.map { it.temperatureC }
    val format = rememberNumberFormat()
    MonitorCard {
        Text(stringResource(R.string.cpu_temperature), style = MaterialTheme.typography.titleMedium)
        Text(
            text =
                if (snapshot.currentTemperatureC.isFinite()) {
                    temperature(format.whole(snapshot.currentTemperatureC))
                } else {
                    stringResource(R.string.value_unavailable)
                },
            style =
                MaterialTheme.typography.displaySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                ),
            modifier = Modifier.padding(top = 8.dp),
        )
        RangeSelector(selectedRange = selectedRange, onSelected = { selectedRange = it })
        if (values.isEmpty()) {
            Text(
                text = stringResource(R.string.no_data_for_period),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = 28.dp),
            )
        } else {
            TemperatureChart(
                values = values,
                startMs = rangeStart,
                endMs = snapshot.loadedAtMs,
                threshold = snapshot.warningThresholdC.toDouble(),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Statistic(
                R.string.minimum,
                temperatures.minOrNull()?.let { temperature(format.whole(it)) }
                    ?: stringResource(R.string.value_unavailable),
            )
            Statistic(
                R.string.average,
                temperatures
                    .takeIf { it.isNotEmpty() }
                    ?.average()
                    ?.let { temperature(format.oneDecimal(it)) }
                    ?: stringResource(R.string.value_unavailable),
            )
            Statistic(
                R.string.maximum,
                temperatures.maxOrNull()?.let { temperature(format.whole(it)) }
                    ?: stringResource(R.string.value_unavailable),
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 14.dp),
        ) {
            DashedLegend(Modifier.width(28.dp).height(8.dp))
            Text(
                text = stringResource(R.string.warning_threshold, snapshot.warningThresholdC),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

@Composable
private fun RangeSelector(selectedRange: HistoryRange, onSelected: (HistoryRange) -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    ) {
        HistoryRange.entries.forEach { range ->
            val selected = range == selectedRange
            val label =
                when (range) {
                    HistoryRange.ONE_HOUR -> R.string.range_1_hour
                    HistoryRange.THREE_HOURS -> R.string.range_3_hours
                    HistoryRange.SIX_HOURS -> R.string.range_6_hours
                }
            // The selection colors animate; clipping to the pill keeps the ripple inside it.
            val background by
                animateColorAsState(
                    if (selected) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerHighest,
                    label = "rangeBackground",
                )
            val textColor by
                animateColorAsState(
                    if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    label = "rangeText",
                )
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.weight(1f)
                        .height(40.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(background)
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { onSelected(range) },
                        ),
            ) {
                Text(
                    text = stringResource(label),
                    color = textColor,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
private fun TemperatureChart(
    values: List<TemperaturePoint>,
    startMs: Long,
    endMs: Long,
    threshold: Double,
) {
    val lineColor = MaterialTheme.colorScheme.primary
    val thresholdColor = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.fillMaxWidth().height(150.dp).padding(vertical = 16.dp)) {
        val minimumY = minOf(values.minOf { it.temperatureC }, threshold) - 2.0
        val maximumY = maxOf(values.maxOf { it.temperatureC }, threshold) + 2.0
        fun y(value: Double): Float =
            size.height * (1f - ((value - minimumY) / (maximumY - minimumY)).toFloat())

        fun x(timeMs: Long): Float =
            size.width * ((timeMs - startMs).toDouble() / (endMs - startMs)).toFloat()

        drawLine(
            color = thresholdColor,
            start = Offset(0f, y(threshold)),
            end = Offset(size.width, y(threshold)),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())),
        )
        val segments = mutableListOf<MutableList<TemperaturePoint>>()
        values.forEach { point ->
            val segment = segments.lastOrNull()
            if (segment == null || point.timeMs - segment.last().timeMs > CHART_GAP_MS) {
                segments += mutableListOf(point)
            } else {
                segment += point
            }
        }
        segments.forEach { segment ->
            if (segment.size == 1) {
                val point = segment.single()
                drawCircle(
                    lineColor,
                    radius = 3.dp.toPx(),
                    center = Offset(x(point.timeMs), y(point.temperatureC)),
                )
            } else {
                val path = Path()
                segment.forEachIndexed { index, point ->
                    if (index == 0) {
                        path.moveTo(x(point.timeMs), y(point.temperatureC))
                    } else {
                        path.lineTo(x(point.timeMs), y(point.temperatureC))
                    }
                }
                drawPath(
                    path,
                    lineColor,
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
                )
            }
        }
    }
}

@Composable
private fun DashedLegend(modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(modifier) {
        drawLine(
            color = color,
            start = Offset(0f, size.height / 2),
            end = Offset(size.width, size.height / 2),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
        )
    }
}

@Composable
private fun Statistic(label: Int, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = stringResource(label),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.padding(top = 3.dp),
        )
    }
}

@Composable
private fun FrequencyCard(clusters: List<ClusterFrequency>) {
    val format = rememberNumberFormat()
    MonitorCard {
        Text(
            SocInfo.current.name?.let { stringResource(R.string.cluster_frequencies_soc, it) }
                ?: stringResource(R.string.cluster_frequencies),
            style = MaterialTheme.typography.titleMedium,
        )
        if (clusters.isEmpty()) {
            Text(
                text = stringResource(R.string.no_live_frequency_data),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 14.dp),
            )
        }
        clusters
            .sortedBy { it.name.ordinal }
            .forEachIndexed { index, cluster ->
                if (index > 0) Spacer(Modifier.height(16.dp)) else Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(clusterName(cluster.name), style = MaterialTheme.typography.bodyLarge)
                        if (cluster.coreCount >= 0) {
                            Text(
                                text =
                                    pluralStringResource(
                                        R.plurals.core_count,
                                        cluster.coreCount,
                                        cluster.coreCount,
                                    ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Text(
                        text =
                            cluster.currentKhz?.let {
                                stringResource(
                                    R.string.gigahertz,
                                    format.twoDecimals(it / KHZ_PER_GHZ),
                                )
                            } ?: stringResource(R.string.value_unavailable),
                        style =
                            MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace
                            ),
                    )
                }
                val progress =
                    if (
                        cluster.currentKhz != null &&
                            cluster.maximumKhz != null &&
                            cluster.maximumKhz > 0L
                    ) {
                        cluster.currentKhz.toDouble() / cluster.maximumKhz
                    } else {
                        0.0
                    }
                ThinProgress(progress, Modifier.padding(top = 8.dp))
            }
    }
}

@Composable
private fun OverheatingCard(warningThresholdC: Int, onWarningThresholdSelected: (Int) -> Unit) {
    val context = LocalContext.current
    val preferences = remember(context) { MonitorPreferences.preferences(context) }
    var enabled by remember {
        mutableStateOf(preferences.getBoolean(MonitorPreferences.WARN_OVERHEATING, false))
    }
    MonitorCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.warn_overheating),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text =
                        stringResource(
                            R.string.overheating_notification_summary,
                            warningThresholdC,
                        ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    preferences.edit().putBoolean(MonitorPreferences.WARN_OVERHEATING, it).apply()
                    if (!it) OverheatNotifier.onNotificationsDisabled(context)
                },
            )
        }
        ThresholdSelector(
            selectedThresholdC = warningThresholdC,
            enabled = enabled,
            onSelected = onWarningThresholdSelected,
        )
    }
}

@Composable
private fun ThresholdSelector(
    selectedThresholdC: Int,
    enabled: Boolean,
    onSelected: (Int) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    ) {
        MonitorPreferences.warningThresholdChoicesC.forEach { thresholdC ->
            val selected = thresholdC == selectedThresholdC
            val background by
                animateColorAsState(
                    when {
                        !enabled -> MaterialTheme.colorScheme.surfaceContainerHighest
                        selected -> MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    label = "thresholdBackground",
                )
            val textColor by
                animateColorAsState(
                    when {
                        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        selected -> MaterialTheme.colorScheme.onPrimaryContainer
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    label = "thresholdText",
                )
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.weight(1f)
                        .height(40.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(background)
                        .selectable(
                            selected = selected,
                            enabled = enabled,
                            role = Role.RadioButton,
                            onClick = { onSelected(thresholdC) },
                        ),
            ) {
                Text(
                    text = temperature(thresholdC.toString()),
                    color = textColor,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
private fun MonitorCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        colors =
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp), content = content)
    }
}

@Composable
private fun ThinProgress(progress: Double, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(3.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(2.dp))
    ) {
        Box(
            Modifier.fillMaxWidth(progress.coerceIn(0.0, 1.0).toFloat())
                .height(3.dp)
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp))
        )
    }
}

@Composable
private fun clusterName(name: ClusterName): String {
    val role =
        stringResource(
            when (name) {
                ClusterName.PRIME -> R.string.prime_cluster
                ClusterName.BIG -> R.string.big_cluster
                ClusterName.LITTLE -> R.string.little_cluster
            }
        )
    val core = SocInfo.current.coreNames[name] ?: return role
    return stringResource(R.string.cluster_with_core, role, core)
}

@Composable
private fun temperature(value: String) = stringResource(R.string.temperature_value, value)

private class MonitorNumberFormat(locale: Locale) {
    private val symbols = DecimalFormatSymbols.getInstance(locale)
    private val whole = DecimalFormat("0", symbols)
    private val oneDecimal = DecimalFormat("0.0", symbols)
    private val twoDecimals = DecimalFormat("0.00", symbols)

    fun whole(value: Double): String = whole.format(value)

    fun oneDecimal(value: Double): String = oneDecimal.format(value)

    fun twoDecimals(value: Double): String = twoDecimals.format(value)
}

@Composable
private fun rememberNumberFormat(): MonitorNumberFormat {
    val locale = LocalConfiguration.current.locales[0]
    return remember(locale) { MonitorNumberFormat(locale) }
}

private const val HOUR_MS = 60L * 60L * 1_000L
// AlarmManager stretches the 1-minute window of an inexact alarm to about 3.75 minutes, so two
// awake samples may be up to ~9 minutes apart. Only a longer gap means the device slept.
private const val CHART_GAP_MS = 12L * 60L * 1_000L
private const val KHZ_PER_GHZ = 1_000_000.0
private const val HISTORY_REFRESH_MS = 30_000L
private const val ACTION_BIND_MONITOR = "org.isoline.monitor.action.BIND_MONITOR"
