/*
 * Copyright (C) 2026 The Isoline Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.isoline.bridge

import android.app.UiModeManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The bridge's tools that read private data (location, usage, system reports: each asks)
 * or change the phone (settings, apps: each asks every time, with no "always"). Every
 * change is written to a journal, and `undo` takes back the newest one.
 */
class SystemTools(private val context: Context, private val gate: Gatekeeper) {

    private val pm = context.packageManager

    fun location(args: List<String>): String {
        if (args.isNotEmpty()) return Reply.usage("precise-location")
        if (!gate.allow("location", context.getString(R.string.what_location), Level.ASK)) return denied()
        val lm = context.getSystemService(LocationManager::class.java)
        if (!lm.isLocationEnabled) return Reply.error("location is off on the phone")
        val provider = PROVIDERS.firstOrNull { it in lm.allProviders && lm.isProviderEnabled(it) }
            ?: return Reply.error("no location provider is on")
        val fix = CompletableFuture<Location?>()
        val cancel = CancellationSignal()
        lm.getCurrentLocation(provider, cancel, context.mainExecutor) { fix.complete(it) }
        val location = try {
            fix.get(LOCATION_TIMEOUT_S, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            cancel.cancel()
            null
        } ?: PROVIDERS.filter { it in lm.allProviders }.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
            ?: return Reply.error("no location fix within $LOCATION_TIMEOUT_S s")
        return Reply.ok(
            JSONObject()
                .put("lat", location.latitude)
                .put("lon", location.longitude)
                .put("accuracy", location.accuracy.toDouble())
                .put("altitude", if (location.hasAltitude()) location.altitude else JSONObject.NULL)
                .put("time", location.time / 1000)
                .put("provider", location.provider),
        )
    }

    fun usage(args: List<String>): String {
        val hours = when (args.size) {
            0 -> 24
            1 -> args[0].toIntOrNull()?.takeIf { it in 1..MAX_USAGE_HOURS } ?: return Reply.usage(USAGE_USAGE)
            else -> return Reply.usage(USAGE_USAGE)
        }
        if (!gate.allow("usage", context.getString(R.string.what_usage, hours), Level.ASK, "usage:$hours")) return denied()
        val end = System.currentTimeMillis()
        val stats = context.getSystemService(UsageStatsManager::class.java)
            .queryAndAggregateUsageStats(end - hours * 3_600_000L, end)
        val apps = stats.values
            .filter { it.totalTimeInForeground > 0 }
            .sortedByDescending { it.totalTimeInForeground }
            .take(MAX_USAGE_APPS)
            .map {
                JSONObject()
                    .put("package", it.packageName)
                    .put("app", label(it.packageName))
                    .put("minutes", it.totalTimeInForeground / 60_000)
                    .put("lastUsed", it.lastTimeUsed / 1000)
            }
        return Reply.ok(JSONObject().put("hours", hours).put("apps", JSONArray(apps)))
    }

    fun dump(args: List<String>): String {
        val service = args.singleOrNull() ?: return Reply.usage(DUMP_USAGE)
        val dumpArgs = DUMPS[service] ?: return Reply.usage(DUMP_USAGE)
        if (!gate.allow("dump", context.getString(R.string.what_dump, service), Level.ASK, "dump:$service")) return denied()
        if (!dumping.compareAndSet(false, true)) return Reply.error("an earlier dump is still running; try again later")
        val (read, write) = ParcelFileDescriptor.createPipe()
        val out = ByteArrayOutputStream()
        var cut = false
        val reader = thread(name = "dump-$service") {
            ParcelFileDescriptor.AutoCloseInputStream(read).use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    val room = DUMP_MAX - out.size()
                    if (room > 0) out.write(buffer, 0, minOf(n, room))
                    if (n > room) cut = true
                }
            }
        }
        val found = CompletableFuture<Boolean>()
        thread(name = "dump-call-$service") {
            try {
                found.complete(runCatching { Debug.dumpService(service, write.fileDescriptor, dumpArgs) }.getOrDefault(false))
                runCatching { write.close() }
            } finally {
                dumping.set(false)
            }
        }
        val exists = try {
            found.get(DUMP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            runCatching { write.close() }
            runCatching { read.close() }
            return Reply.error("$service did not answer within ${DUMP_TIMEOUT_MS / 1000} s")
        }
        reader.join(DUMP_TIMEOUT_MS)
        if (!exists) return Reply.error("no service $service on this phone")
        val text = out.toString(Charsets.UTF_8.name())
        return Reply.ok(if (cut || reader.isAlive) "$text\n[cut at ${DUMP_MAX / 1024} KB]" else text)
    }

    fun settingsPut(args: List<String>): String {
        if (args.size != 3) return Reply.usage(PUT_USAGE)
        val (table, key, value) = args
        val range = SETTABLE["$table/$key"] ?: return Reply.usage(PUT_USAGE)
        val number = value.toIntOrNull()?.takeIf { it in range }
            ?: return Reply.usage("$table/$key takes a number from ${range.first} to ${range.last}")
        val old = read(table, key)
        val what = context.getString(R.string.what_setting_put, "$table/$key", old ?: NONE, value)
        if (!gate.allow("settings.put", what, Level.CHANGE)) return denied()
        val before = synchronized(CHANGE_LOCK) {
            val now = read(table, key)
            write(table, key, number.toString())
            journal.push(JSONObject().put("type", "setting").put("table", table).put("key", key).put("old", now ?: JSONObject.NULL))
            now
        }
        return Reply.ok(JSONObject().put("table", table).put("key", key).put("old", before ?: JSONObject.NULL).put("value", number.toString()))
    }

    fun theme(args: List<String>): String {
        val ui = context.getSystemService(UiModeManager::class.java)
        val name = args.singleOrNull()
        if (args.isEmpty()) {
            if (!gate.allow("theme", "the phone's theme", Level.FREE)) return denied()
            return Reply.ok(JSONObject().put("theme", THEMES.entries.firstOrNull { it.value == ui.nightMode }?.key ?: "auto").put("dark", night()))
        }
        val mode = THEMES[name] ?: return Reply.usage(THEME_USAGE)
        val what = context.getString(R.string.what_theme, name)
        if (!gate.allow("theme", what, Level.ASK, scope = "theme:$name")) return denied()
        ui.nightMode = mode
        return Reply.ok(JSONObject().put("theme", name))
    }

    private fun night() =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    fun app(args: List<String>): String {
        if (args.size != 2 || args[0] !in listOf("disable", "enable")) return Reply.usage(APP_USAGE)
        val (op, pkg) = args
        val info = try {
            pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS)
        } catch (e: PackageManager.NameNotFoundException) {
            return Reply.error("no app $pkg")
        }
        refusal(info)?.let { return Reply.denied(it) }
        val new = if (op == "disable") PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        val what = context.getString(if (op == "disable") R.string.what_app_disable else R.string.what_app_enable, label(pkg), pkg)
        if (!gate.allow("app.$op", what, Level.CHANGE)) return denied()
        synchronized(CHANGE_LOCK) {
            val old = pm.getApplicationEnabledSetting(pkg)
            pm.setApplicationEnabledSetting(pkg, new, 0)
            journal.push(JSONObject().put("type", "app").put("package", pkg).put("old", old))
        }
        return Reply.ok(JSONObject().put("package", pkg).put("app", label(pkg)).put("enabled", op == "enable"))
    }

    fun changes(args: List<String>): String {
        if (args.isNotEmpty()) return Reply.usage("changes")
        if (!gate.allow("changes", "the bridge's changes", Level.FREE)) return denied()
        return Reply.ok(JSONArray(journal.all()))
    }

    fun undo(args: List<String>): String {
        if (args.isNotEmpty()) return Reply.usage("undo")
        val last = journal.peek() ?: return Reply.error("nothing to undo")
        val result = when (last.getString("type")) {
            "setting" -> {
                val table = last.getString("table")
                val key = last.getString("key")
                val old = if (last.isNull("old")) null else last.getString("old")
                val now = read(table, key)
                val what = context.getString(R.string.what_setting_put, "$table/$key", now ?: NONE, old ?: NONE)
                if (!gate.allow("undo", what, Level.CHANGE)) return denied()
                synchronized(CHANGE_LOCK) {
                    if (!journal.isNewest(last)) return Reply.error(CHANGED_MEANWHILE)
                    write(table, key, old)
                    journal.pop(last)
                }
                JSONObject().put("table", table).put("key", key).put("value", old ?: JSONObject.NULL)
            }
            "app" -> {
                val pkg = last.getString("package")
                val old = last.getInt("old")
                val enable = old != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER &&
                    old != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                val info = try {
                    pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS)
                } catch (e: PackageManager.NameNotFoundException) {
                    synchronized(CHANGE_LOCK) { journal.pop(last) }
                    return Reply.error("$pkg is no longer installed; dropped from the changes")
                }
                refusal(info)?.let { return Reply.denied(it) }
                val what = context.getString(if (enable) R.string.what_app_enable else R.string.what_app_disable, label(pkg), pkg)
                if (!gate.allow("undo", what, Level.CHANGE)) return denied()
                synchronized(CHANGE_LOCK) {
                    if (!journal.isNewest(last)) return Reply.error(CHANGED_MEANWHILE)
                    refusal(pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS))?.let { return Reply.denied(it) }
                    pm.setApplicationEnabledSetting(pkg, old, 0)
                    journal.pop(last)
                }
                JSONObject().put("package", pkg).put("enabled", enable)
            }
            else -> return Reply.error("unknown change ${last.getString("type")}")
        }
        return Reply.ok(result)
    }

    private fun refusal(info: ApplicationInfo): String? {
        val pkg = info.packageName
        val keyboard = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        return when {
            info.flags and ApplicationInfo.FLAG_SYSTEM != 0 -> "$pkg is part of the system; only apps the user installed can be turned off or on"
            keyboard?.substringBefore('/') == pkg -> "$pkg is the keyboard in use"
            else -> null
        }
    }

    private fun read(table: String, key: String): String? {
        val resolver = context.contentResolver
        return when (table) {
            "system" -> Settings.System.getString(resolver, key)
            "secure" -> Settings.Secure.getString(resolver, key)
            else -> Settings.Global.getString(resolver, key)
        }
    }

    private fun write(table: String, key: String, value: String?) {
        val resolver = context.contentResolver
        when (table) {
            "system" -> Settings.System.putString(resolver, key, value)
            "secure" -> Settings.Secure.putString(resolver, key, value)
            else -> Settings.Global.putString(resolver, key, value)
        }
    }

    private fun label(pkg: String): String = try {
        pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS).loadLabel(pm).toString()
    } catch (e: Exception) {
        pkg
    }

    private fun denied() = Reply.denied("the user said no, or did not answer in time")

    private val journal = Journal(File(context.filesDir, "changes.json"))

    /** The changes made through the bridge, newest last, at most [MAX] of them. */
    private class Journal(private val file: File) {
        private fun load(): MutableList<JSONObject> = synchronized(Journal::class.java) {
            if (!file.isFile) return mutableListOf()
            val array = runCatching { JSONArray(file.readText()) }.getOrElse { JSONArray() }
            MutableList(array.length()) { array.getJSONObject(it) }
        }

        private fun save(entries: List<JSONObject>) {
            file.writeText(JSONArray(entries.takeLast(MAX)).toString())
        }

        fun all(): List<JSONObject> = load()

        fun peek(): JSONObject? = load().lastOrNull()

        fun push(entry: JSONObject) = synchronized(Journal::class.java) {
            save(load() + entry.put("time", System.currentTimeMillis() / 1000))
        }

        fun isNewest(entry: JSONObject) = load().lastOrNull()?.toString() == entry.toString()

        /** Drops [entry] if it is still the newest: another undo may have taken it meanwhile. */
        fun pop(entry: JSONObject) = synchronized(Journal::class.java) {
            val entries = load()
            if (entries.lastOrNull()?.toString() == entry.toString()) save(entries.dropLast(1))
        }

        companion object {
            const val MAX = 50
        }
    }

    companion object {
        private const val NONE = "-"
        private const val CHANGED_MEANWHILE = "the newest change is no longer this one; run undo again"

        /** One change (applied and written to the journal) at a time. */
        private val CHANGE_LOCK = Any()
        private val PROVIDERS = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        private const val LOCATION_TIMEOUT_S = 30L

        private const val MAX_USAGE_HOURS = 24 * 7
        private const val MAX_USAGE_APPS = 30
        const val USAGE_USAGE = "usage [hours, 1 to 168]"

        /** Reports that only read; arguments are fixed, as some services also take ones that write. */
        val DUMPS: Map<String, Array<String>> = mapOf(
            "battery" to emptyArray(),
            "batterystats" to arrayOf("--charged"),
            "cpuinfo" to emptyArray(),
            "meminfo" to emptyArray(),
            "power" to emptyArray(),
            "deviceidle" to emptyArray(),
            "procstats" to emptyArray(),
            "thermalservice" to emptyArray(),
        )
        val DUMP_USAGE = "dump ${DUMPS.keys.joinToString("|")}"
        private const val DUMP_MAX = 200 * 1024

        /** A dump stuck in a service can't be cancelled: no second one starts until it returns. */
        private val dumping = AtomicBoolean(false)
        private const val DUMP_TIMEOUT_MS = 30_000L

        /** The settings `settings put` may change, each with the numbers it takes. */
        val SETTABLE: Map<String, IntRange> = mapOf(
            "system/screen_brightness" to 0..255,
            "system/screen_brightness_mode" to 0..1,
            "system/screen_off_timeout" to 15_000..1_800_000,
            "system/accelerometer_rotation" to 0..1,
            "system/haptic_feedback_enabled" to 0..1,
            "secure/doze_always_on" to 0..1,
            "global/adaptive_battery_management_enabled" to 0..1,
            "global/wifi_scan_always_enabled" to 0..1,
            "global/ble_scan_always_enabled" to 0..1,
        )
        val THEMES = mapOf("light" to UiModeManager.MODE_NIGHT_NO, "dark" to UiModeManager.MODE_NIGHT_YES, "auto" to UiModeManager.MODE_NIGHT_AUTO)
        const val THEME_USAGE = "theme [light|dark|auto]"
        val PUT_USAGE = "settings put <table> <key> <number>, one of: " +
            SETTABLE.entries.joinToString(", ") { "${it.key.replace('/', ' ')} (${it.value.first}-${it.value.last})" }
        const val APP_USAGE = "app disable|enable <package>"
    }
}
