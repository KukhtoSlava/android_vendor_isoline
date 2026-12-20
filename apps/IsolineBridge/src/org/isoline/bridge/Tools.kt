/*
 * Copyright (C) 2026 The Isoline Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.isoline.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.net.Uri
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

/**
 * The bridge's commands, as `omalauncher <command> ...` in the launcher's Linux:
 *
 *   media                                   what plays, in every app's media session
 *   media play|pause|toggle|next|previous|stop [package]
 *   apps                                    the apps with a launcher icon
 *   launch <package>                        opens an app
 *   settings system|global|secure <key>     reads a setting; secure ones ask
 *   intent <action> [uri] [package]         starts an activity; asks
 *   precise-location, usage [hours], dump <service>
 *                                           read private data; ask
 *   settings put <table> <key> <n>, app disable|enable <package>, undo
 *                                           change the phone; ask every time
 *   changes                                 what the bridge changed, for undo
 *
 * The launcher passes every command it doesn't know itself here, so a new tool needs only
 * this file (and HELP, which `omalauncher help` prints).
 */
class Tools(private val context: Context, private val gate: Gatekeeper) {

    private val system = SystemTools(context, gate)
    private val personal = PersonalTools(context, gate)
    private val shell = ShellTools(context, gate)

    fun run(args: List<String>): String = when (args.firstOrNull()) {
        "media" -> media(args.drop(1))
        "apps" -> apps()
        "launch" -> launch(args.drop(1))
        "settings" -> if (args.getOrNull(1) == "put") system.settingsPut(args.drop(2)) else settings(args.drop(1))
        "intent" -> intent(args.drop(1))
        "precise-location" -> system.location(args.drop(1))
        "usage" -> system.usage(args.drop(1))
        "dump" -> system.dump(args.drop(1))
        "sh" -> shell.sh(args.drop(1))
        "app" -> system.app(args.drop(1))
        "theme" -> system.theme(args.drop(1))
        "location" -> system.location(args.drop(1))
        "calendar" -> personal.calendar(args.drop(1))
        "contacts" -> personal.contacts(args.drop(1))
        "sms" -> personal.sms(args.drop(1))
        "calls" -> personal.calls(args.drop(1))
        "call" -> personal.call(args.drop(1))
        "changes" -> system.changes(args.drop(1))
        "undo" -> system.undo(args.drop(1))
        "bridge-help" -> Reply.ok(HELP)
        else -> Reply.usage("unknown command '${args.firstOrNull()}'; omalauncher help lists them")
    }

    private fun sessions(): List<MediaController> =
        context.getSystemService(MediaSessionManager::class.java).getActiveSessions(null)

    private fun media(args: List<String>): String {
        if (args.isEmpty()) {
            if (!gate.allow("media", "what plays", Level.FREE)) return denied()
            return Reply.ok(JSONArray(sessions().map(::describe)))
        }
        val action = args[0]
        if (action !in MEDIA_ACTIONS || args.size > 2) {
            return Reply.usage("media [${MEDIA_ACTIONS.joinToString("|")} [package]]")
        }
        val all = sessions()
        val target = args.getOrNull(1)?.let { pkg -> all.firstOrNull { it.packageName == pkg } }
            ?: all.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: all.firstOrNull()
            ?: return Reply.error(args.getOrNull(1)?.let { "no media session of $it" } ?: "nothing plays")
        if (args.size == 2 && target.packageName != args[1]) return Reply.error("no media session of ${args[1]}")
        if (!gate.allow("media.control", "$action in ${target.packageName}", Level.FREE)) return denied()
        val controls = target.transportControls
        when (action) {
            "play" -> controls.play()
            "pause" -> controls.pause()
            "toggle" ->
                if (target.playbackState?.state == PlaybackState.STATE_PLAYING) controls.pause() else controls.play()
            "next" -> controls.skipToNext()
            "previous" -> controls.skipToPrevious()
            "stop" -> controls.stop()
        }
        return Reply.ok(describe(target))
    }

    private fun describe(controller: MediaController): JSONObject {
        val metadata = controller.metadata
        val state = controller.playbackState
        return JSONObject().apply {
            put("package", controller.packageName)
            put("app", label(controller.packageName))
            put("state", stateName(state?.state ?: PlaybackState.STATE_NONE))
            metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.let { put("title", it) }
            metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.let { put("artist", it) }
            metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.let { put("album", it) }
            metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 }?.let { put("duration", it) }
            state?.position?.takeIf { it >= 0 }?.let { put("position", it) }
        }
    }

    private fun stateName(state: Int) = when (state) {
        PlaybackState.STATE_PLAYING -> "playing"
        PlaybackState.STATE_PAUSED -> "paused"
        PlaybackState.STATE_STOPPED -> "stopped"
        PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "buffering"
        PlaybackState.STATE_ERROR -> "error"
        else -> "none"
    }

    private fun apps(): String {
        if (!gate.allow("apps", "the list of apps", Level.FREE)) return denied()
        val pm = context.packageManager
        val launchable = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val apps = launchable.map { it.activityInfo.packageName }.distinct()
            .map { pkg -> pkg to label(pkg) }
            .sortedBy { it.second.lowercase() }
            .map { (pkg, name) -> JSONObject().put("package", pkg).put("name", name) }
        return Reply.ok(JSONArray(apps))
    }

    private fun launch(args: List<String>): String {
        val pkg = args.singleOrNull() ?: return Reply.usage("launch <package>")
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return Reply.error("no app $pkg with a launcher icon")
        if (!gate.allow("launch", "open ${label(pkg)} ($pkg)", Level.FREE)) return denied()
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return Reply.ok(JSONObject().put("package", pkg).put("name", label(pkg)))
    }

    private fun settings(args: List<String>): String {
        if (args.size != 2) return Reply.usage("settings system|global|secure <key>")
        val (table, key) = args
        val resolver = context.contentResolver
        val level = if (table == "secure") Level.ASK else Level.FREE
        val read: () -> String? = when (table) {
            "system" -> { -> Settings.System.getString(resolver, key) }
            "global" -> { -> Settings.Global.getString(resolver, key) }
            "secure" -> { -> Settings.Secure.getString(resolver, key) }
            else -> return Reply.usage("settings system|global|secure <key>")
        }
        if (!gate.allow("settings.$table", context.getString(R.string.what_setting, "$table/$key"), level, "settings.$table:$key")) {
            return denied()
        }
        return Reply.ok(JSONObject().put("table", table).put("key", key).put("value", read() ?: JSONObject.NULL))
    }

    private fun intent(args: List<String>): String {
        if (args.isEmpty() || args.size > 3 || args[0].isEmpty()) return Reply.usage(INTENT_USAGE)
        val action = INTENT_ACTIONS[args[0]] ?: args[0]
        if (action !in INTENT_ACTIONS.values && action !in OTHER_INTENT_ACTIONS && !action.startsWith("android.settings.")) {
            return Reply.usage("intent opens only view, dial, sendto, settings, android.settings.*, ${OTHER_INTENT_ACTIONS.joinToString(", ")}; calls go through call <number>")
        }
        val data = args.getOrNull(1)?.takeIf { it.isNotEmpty() }
        // A content:// or file:// target would be opened with the bridge's identity, not Linux's.
        val scheme = data?.let { Uri.parse(it).scheme?.lowercase() }
        if (scheme == "content" || scheme == "file") return Reply.usage("intent takes no content:// or file:// uri")
        val intent = Intent(action)
        data?.let { intent.data = Uri.parse(it) }
        args.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { intent.setPackage(it) }
        val target = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            ?: return Reply.error("no app handles $action${data?.let { " $it" }.orEmpty()}")
        // Launch the activity the user is asked about, even if the default app changes while the question waits.
        intent.component = ComponentName(target.packageName, target.name)
        val app = label(target.packageName)
        val shown = action.removePrefix("android.intent.action.") + data?.let { " $it" }.orEmpty()
        // "Always" covers this exact request only: the same action and link, in the same activity.
        val scope = "intent:" + JSONArray(listOf(action, target.packageName, target.name, data.orEmpty()))
        if (!gate.allow("intent:$action", context.getString(R.string.what_intent, shown, app), Level.ASK, scope)) {
            return denied()
        }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return Reply.ok(JSONObject().put("action", action).put("app", app))
    }

    private fun label(pkg: String): String = try {
        context.packageManager.getApplicationInfo(pkg, 0).loadLabel(context.packageManager).toString()
    } catch (e: Exception) {
        pkg
    }

    private fun denied() = Reply.denied("the user said no, or did not answer in time")

    companion object {
        val INTENT_ACTIONS = mapOf(
            "view" to Intent.ACTION_VIEW,
            "dial" to Intent.ACTION_DIAL,
            "sendto" to Intent.ACTION_SENDTO,
            "settings" to Settings.ACTION_SETTINGS,
        )
        val OTHER_INTENT_ACTIONS = setOf(Intent.ACTION_WEB_SEARCH, Intent.ACTION_INSERT, Intent.ACTION_SEARCH)
        const val INTENT_USAGE = "intent view|dial|sendto|settings|<action> [uri] [package]"

        val HELP = """
            |The phone's Isoline bridge, for what the launcher itself may not do:
            |       omalauncher media          what plays, in any app: [{package, app, state,
            |                                  title, artist, album, duration, position}]
            |       omalauncher media play|pause|toggle|next|previous|stop [package]
            |                                  controls what plays (or that app's player)
            |       omalauncher apps           the apps with an icon: [{package, name}]
            |       omalauncher launch <package>
            |                                  opens an app on the phone
            |       omalauncher settings system|global|secure <key>
            |                                  reads an Android setting: {table, key, value};
            |                                  a secure one asks the user on the phone
            |       omalauncher intent view|dial|sendto|settings|<action> [uri] [package]
            |                                  opens something on the phone for the user:
            |                                  a link (view https://...), the dialer with a
            |                                  number (dial tel:+48...), a new text (sendto
            |                                  smsto:+48...), a settings screen
            |                                  (android.settings.WIFI_SETTINGS); asks the
            |                                  user first: {action, app}
            |       omalauncher location       the same as precise-location
            |       omalauncher calendar [days]
            |                                  the coming events, 7 days by default: [{title,
            |                                  start, end, allDay, location, calendar}]; asks
            |       omalauncher contacts [name or number]
            |                                  the user's contacts with phone numbers:
            |                                  [{name, phones}]; asks
            |       omalauncher sms [list [count] [number]]
            |                                  the newest texts, 20 by default, or those with
            |                                  one number: [{number, name, time, sent, read,
            |                                  text}]; one-time codes are hidden; asks
            |       omalauncher sms send <number> <text>
            |                                  sends a text; asks every time, showing it
            |       omalauncher calls [count]  the newest calls: [{number, name, type, time,
            |                                  seconds}]; asks
            |       omalauncher call <number>  places a call; asks every time
            |       omalauncher precise-location
            |                                  the phone's location to a few metres, where
            |                                  omalauncher location is only approximate:
            |                                  {lat, lon, accuracy (m), altitude, time,
            |                                  provider}; asks
            |       omalauncher usage [hours]  which apps were open and how long, last 24 h
            |                                  by default: {hours, apps: [{package, app,
            |                                  minutes, lastUsed}]}; asks
            |       omalauncher dump ${SystemTools.DUMPS.keys.joinToString("|")}
            |                                  a system report as text (dumpsys), for
            |                                  battery drain, heat, memory; asks
            |       omalauncher sh [--timeout=seconds] <command>
            |                                  runs a command on the phone as adb shell would:
            |                                  logcat -d, dumpsys, getprop, pm, am, cmd,
            |                                  settings, input, screencap, files in /sdcard.
            |                                  One argument is run as it is (pipes allowed);
            |                                  several are quoted. A plain command that only
            |                                  reads asks once per program; anything else asks
            |                                  every time: {exit, output, cut}; 30 s by default, 50 at most
            |       omalauncher settings put <table> <key> <number>
            |                                  changes one of: ${SystemTools.SETTABLE.keys.joinToString(", ")}
            |       omalauncher app disable|enable <package>
            |                                  turns an app the user installed off or on
            |       omalauncher theme [light|dark|auto]
            |                                  the phone's light or dark theme, for every app,
            |                                  the shade and the launcher; without an argument
            |                                  tells which: {theme, dark}; asks
            |       omalauncher changes        the changes made through here, newest last
            |       omalauncher undo           takes back the newest change
            |A request the user must confirm waits up to a minute; refused or not
            |answered, it exits 3. Changes ask every time.
        """.trimMargin()
        val MEDIA_ACTIONS = listOf("play", "pause", "toggle", "next", "previous", "stop")
    }
}
