package org.isoline.monitor

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Owns all access to the monitor's credential-encrypted SQLite database. */
class MonitorDatabase(context: Context) :
    SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(database: SQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE samples (
                time_ms INTEGER NOT NULL,
                elapsed_ms INTEGER NOT NULL,
                cpu_temp_c REAL,
                battery_temp_c REAL,
                cpu_load_pct REAL,
                mem_used_gb REAL,
                mem_total_gb REAL,
                swap_used_gb REAL,
                prime_khz INTEGER,
                big_khz INTEGER,
                little_khz INTEGER
            )
            """
                .trimIndent()
        )
        database.execSQL("CREATE INDEX samples_time_ms_idx ON samples(time_ms)")
    }

    override fun onUpgrade(database: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun insert(sample: DeviceSample) {
        val values =
            ContentValues().apply {
                put("time_ms", sample.timeMs)
                put("elapsed_ms", sample.elapsedMs)
                putFinite("cpu_temp_c", sample.cpuTemperatureC)
                putFinite("battery_temp_c", sample.batteryTemperatureC)
                putFinite("cpu_load_pct", sample.cpuLoadPercent)
                putFinite("mem_used_gb", sample.memoryUsedGb)
                putFinite("mem_total_gb", sample.memoryTotalGb)
                putFinite("swap_used_gb", sample.swapUsedGb)
                putNullable("prime_khz", sample.frequency(ClusterName.PRIME))
                putNullable("big_khz", sample.frequency(ClusterName.BIG))
                putNullable("little_khz", sample.frequency(ClusterName.LITTLE))
            }

        writableDatabase.apply {
            beginTransaction()
            try {
                // Do not batch in memory: the process may be killed between alarm deliveries.
                insertOrThrow("samples", null, values)
                delete("samples", "time_ms < ?", arrayOf((sample.timeMs - RETENTION_MS).toString()))
                setTransactionSuccessful()
            } finally {
                endTransaction()
            }
        }
    }

    fun queryTemperatures(startMs: Long, endMs: Long): List<TemperaturePoint> {
        val points = mutableListOf<TemperaturePoint>()
        readableDatabase
            .query(
                "samples",
                arrayOf("time_ms", "cpu_temp_c"),
                "time_ms >= ? AND time_ms <= ? AND cpu_temp_c IS NOT NULL",
                arrayOf(startMs.toString(), endMs.toString()),
                null,
                null,
                "time_ms ASC",
            )
            .use { cursor ->
                while (cursor.moveToNext()) {
                    val temperature = cursor.getDouble(1)
                    if (temperature.isFinite()) {
                        points += TemperaturePoint(cursor.getLong(0), temperature)
                    }
                }
            }
        return points
    }

    private fun DeviceSample.frequency(name: ClusterName): Long? =
        clusters.firstOrNull { it.name == name }?.currentKhz

    private fun ContentValues.putFinite(key: String, value: Double) {
        if (value.isFinite()) put(key, value) else putNull(key)
    }

    private fun ContentValues.putNullable(key: String, value: Long?) {
        if (value != null) put(key, value) else putNull(key)
    }

    private companion object {
        const val DATABASE_NAME = "monitor.db"
        const val DATABASE_VERSION = 1
        const val RETENTION_MS = 7L * 24L * 60L * 60L * 1_000L
    }
}
