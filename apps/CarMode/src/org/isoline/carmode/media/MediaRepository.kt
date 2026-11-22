/*
 * Copyright (C) 2026 The Isoline Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.isoline.carmode.media

import android.app.ActivityOptions
import android.app.BroadcastOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerExemptionManager
import android.os.SystemClock
import android.service.media.MediaBrowserService
import android.util.Log
import android.view.KeyEvent
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.isoline.carmode.CarModeController

/** What the media card shows: one player, or nothing (with the last player to continue in). */
sealed interface MediaState {
    /**
     * Nothing to show; [lastPackage]/[lastLabel]: the player used last, if known. With no
     * player used yet, the default music app instead, and [isFallback] is set: the card
     * offers to open it rather than to continue in it.
     */
    data class Empty(
        val lastPackage: String?,
        val lastLabel: String?,
        val isFallback: Boolean = false,
    ) : MediaState

    data class Playing(
        val packageName: String,
        val appLabel: String,
        val title: String?,
        val subtitle: String?,
        val art: Bitmap?,
        val isPlaying: Boolean,
        // Position at [updateTime] (SystemClock.elapsedRealtime) and the playback speed:
        // the card extrapolates the current position from them.
        val position: Long,
        val updateTime: Long,
        val speed: Float,
        val duration: Long,
        val canSkipPrevious: Boolean,
        val canSkipNext: Boolean,
        /**
         * The last track of a player that has no live session (closed, or an empty session):
         * shown from what was remembered; play resumes it (step 20, see resume).
         */
        val resumable: Boolean = false,
    ) : MediaState
}

/**
 * The media session the car screen's card shows (step 18, plan section 3): of the active
 * sessions (MediaSessionManager, MEDIA_CONTENT_CONTROL), the one that plays, otherwise the
 * one active most recently. The player last shown and its last track (title, artist,
 * artwork) are remembered: with no live session the card shows that track, and play
 * resumes it in its player (step 20). Main thread; [start] and [stop] with the car screen.
 */
class MediaRepository(context: Context) {
    private val context = context.applicationContext
    private val sessions = this.context.getSystemService(MediaSessionManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val prefs = CarModeController.prefs(this.context)
    // The last track's artwork, written off the main thread.
    private val artFile = File(this.context.filesDir, "last_media_art.png")
    // The artwork bitmap kept last (see remember), and the remembered track's artwork in
    // memory (track key to bitmap): no file read on the main thread.
    private var lastArtKey: Pair<Int, Int>? = null
    private var cachedArt: Pair<String, Bitmap>? = null
    // A resume in progress: the player's browser connection, kept until it plays.
    private var resumeBrowser: MediaBrowser? = null
    private var resumeToken = 0

    private val _state = MutableStateFlow<MediaState>(emptyState())
    val state: StateFlow<MediaState> = _state

    private var controller: MediaController? = null
    private var started = false
    // All active sessions, each watched: a change in any of them can change the choice
    // (one starts playing, the shown one pauses while another plays).
    private var active: List<MediaController> = emptyList()
    private val watching = ArrayList<MediaController>()

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { list -> watch(list.orEmpty()) }

    private val sessionCallback =
        object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) = choose()

            override fun onMetadataChanged(metadata: MediaMetadata?) = choose()

            override fun onSessionDestroyed() = watch(activeSessions())
        }

    fun start() {
        if (started) return
        started = true
        runCatching { sessions.addOnActiveSessionsChangedListener(sessionsListener, null, main) }
            .onFailure { Log.w(TAG, "cannot follow media sessions", it) }
        watch(activeSessions())
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { sessions.removeOnActiveSessionsChangedListener(sessionsListener) }
        unwatch()
        endResume()
        controller = null
        _state.value = emptyState()
    }

    fun playPause() {
        val c = controller
        if (c == null) {
            // The remembered track of a closed player.
            (_state.value as? MediaState.Playing)?.takeIf { it.resumable }
                ?.let { resume(it.packageName) }
            return
        }
        if (c.playbackState?.state == PlaybackState.STATE_PLAYING) {
            c.transportControls.pause()
        } else {
            c.transportControls.play()
        }
    }

    fun skipPrevious() = controller?.transportControls?.skipToPrevious()

    fun skipNext() = controller?.transportControls?.skipToNext()

    /** Opens the player full screen: its session activity, else its launcher activity. */
    fun openPlayer() {
        val c = controller
        if (c == null) {
            (_state.value as? MediaState.Playing)?.let { launch(it.packageName) }
            return
        }
        val session = c.sessionActivity
        if (session != null) {
            // The car screen sends it while on screen: it opts in to the start (since A14
            // the sender's visibility only counts when it says so).
            val options = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE)
                .toBundle()
            runCatching { session.send(context, 0, null, null, null, null, options) }
                .onSuccess { return }
                .onFailure { Log.w(TAG, "cannot open the player's session activity", it) }
        }
        launch(c.packageName)
    }

    /**
     * Empty state: continue in the player used last — that player, not whichever app the
     * system would route a media key to (see [resume]).
     */
    fun continueLast() {
        val empty = _state.value as? MediaState.Empty ?: return
        val pkg = empty.lastPackage ?: return
        if (!installed(pkg)) {
            // Uninstalled while shown (no package receiver here): show what is left instead.
            _state.value = emptyState()
            return
        }
        // Nothing to resume in a player never used here: just open it.
        if (empty.isFallback) launch(pkg) else resume(pkg)
    }

    /**
     * Plays [pkg]'s last track without opening it, as the system's media resumption does:
     *  1. a paused session of it with a track: play;
     *  2. its MediaBrowserService asked for the recent root (BrowserRoot.EXTRA_RECENT): the
     *     player brings up its session with the last track, which is told to prepare and
     *     play;
     *  3. a play media key to its media button receiver (players without a browser, or
     *     whose browser did not start playing in time);
     *  4. the player opened.
     */
    private fun resume(pkg: String) {
        activeSessions()
            .firstOrNull { it.packageName == pkg && hasTrack(it) }
            ?.let {
                it.transportControls.play()
                return
            }
        endResume()
        val token = ++resumeToken
        val service = context.packageManager
            .queryIntentServices(
                Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(pkg), 0)
            .firstOrNull()?.serviceInfo
        if (service == null) {
            mediaButton(pkg)
            return
        }
        log("resume $pkg: recent root of ${service.name}")
        val hints = Bundle().apply {
            putBoolean(MediaBrowserService.BrowserRoot.EXTRA_RECENT, true)
        }
        lateinit var browser: MediaBrowser
        browser = MediaBrowser(
            context,
            ComponentName(service.packageName, service.name),
            object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() {
                    if (token != resumeToken) return
                    runCatching {
                        val c = MediaController(context, browser.sessionToken)
                        c.transportControls.prepare()
                        c.transportControls.play()
                    }.onFailure { log("resume $pkg: $it") }
                }

                override fun onConnectionFailed() {
                    if (token != resumeToken) return
                    log("resume $pkg: no recent root")
                    endResume()
                    mediaButton(pkg)
                }

                // The player's service went away before it played: the media key instead.
                override fun onConnectionSuspended() {
                    if (token != resumeToken) return
                    log("resume $pkg: browser connection lost")
                    endResume()
                    mediaButton(pkg)
                }
            },
            hints,
        )
        resumeBrowser = browser
        runCatching { browser.connect() }.onFailure {
            endResume()
            mediaButton(pkg)
            return
        }
        // Not playing in time (the player ignored the hint): the media key, then done.
        main.postDelayed({
            if (token != resumeToken) return@postDelayed
            if (!isPlaying(pkg)) {
                log("resume $pkg: not playing yet, media key")
                mediaButton(pkg)
            }
            main.postDelayed({ if (token == resumeToken) endResume() }, RESUME_KEEP_MS)
        }, RESUME_WAIT_MS)
    }

    // The play key to the player's own media button receiver; no receiver: open it.
    private fun mediaButton(pkg: String) {
        val receiver = context.packageManager
            .queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg), 0)
            .firstOrNull()?.activityInfo
        if (receiver == null) {
            log("resume $pkg: no media button receiver, opening it")
            launch(pkg)
            return
        }
        val component = ComponentName(receiver.packageName, receiver.name)
        // As the system sends media keys: the player may start its playback foreground
        // service from the background for a while (START_FOREGROUND_SERVICES_FROM_BACKGROUND,
        // privapp allowlist); without it a closed player could not start playing.
        val options = BroadcastOptions.makeBasic().apply {
            setTemporaryAppAllowlist(
                MEDIA_KEY_ALLOWLIST_MS,
                PowerExemptionManager.TEMPORARY_ALLOW_LIST_TYPE_FOREGROUND_SERVICE_ALLOWED,
                PowerExemptionManager.REASON_MEDIA_BUTTON,
                "car mode: resume",
            )
        }.toBundle()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val intent = Intent(Intent.ACTION_MEDIA_BUTTON)
                .setComponent(component)
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, KeyEvent.KEYCODE_MEDIA_PLAY))
            runCatching { context.sendBroadcast(intent, null, options) }
                .onFailure { log("resume $pkg: media key failed: $it") }
        }
    }

    private fun endResume() {
        resumeToken++
        resumeBrowser?.let { runCatching { it.disconnect() } }
        resumeBrowser = null
    }

    private fun isPlaying(pkg: String) =
        activeSessions().any {
            it.packageName == pkg && hasTrack(it) &&
                it.playbackState?.state == PlaybackState.STATE_PLAYING
        }

    private fun launch(pkg: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "cannot open $pkg", it) }
    }

    private fun activeSessions(): List<MediaController> =
        runCatching { sessions.getActiveSessions(null as ComponentName?) }
            .onFailure { Log.w(TAG, "cannot read media sessions", it) }
            .getOrDefault(emptyList())

    private fun watch(list: List<MediaController>) {
        if (!started) return
        unwatch()
        active = list
        for (c in list) {
            c.registerCallback(sessionCallback, main)
            watching.add(c)
        }
        choose()
    }

    private fun unwatch() {
        watching.forEach { it.unregisterCallback(sessionCallback) }
        watching.clear()
        active = emptyList()
    }

    // The list comes ordered by priority, most recently active first. A session without
    // a track (stopped and emptied, as Twelve's after its queue is cleared, or one still
    // starting up) is not shown: the remembered track is, and play resumes it.
    private fun choose() {
        if (!started) return
        val withTrack = active.filter { hasTrack(it) }
        controller =
            withTrack.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                ?: withTrack.firstOrNull()
        if (controller?.playbackState?.state == PlaybackState.STATE_PLAYING) endResume()
        refresh()
    }

    private fun hasTrack(c: MediaController): Boolean {
        val meta = c.metadata ?: return false
        return !meta.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank() ||
            !meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).isNullOrBlank()
    }

    private fun refresh() {
        val c = controller
        if (c == null) {
            _state.value = emptyState()
            return
        }
        val meta = c.metadata
        val playback = c.playbackState
        val label = appLabel(c.packageName)
        val actions = playback?.actions ?: 0L
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val subtitle = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)
        val art = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        remember(c.packageName, title, subtitle, art)
        _state.value =
            MediaState.Playing(
                packageName = c.packageName,
                appLabel = label,
                title = title,
                subtitle = subtitle,
                art = art,
                isPlaying = playback?.state == PlaybackState.STATE_PLAYING,
                position = playback?.position ?: 0L,
                updateTime = playback?.lastPositionUpdateTime ?: SystemClock.elapsedRealtime(),
                speed = playback?.playbackSpeed ?: 0f,
                duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
                canSkipPrevious = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
                canSkipNext = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
            )
    }

    /**
     * The last player and its track. The artwork (scaled down) is kept in memory and written
     * in the background through a temporary file; [PREF_LAST_ART_FOR] names the track the
     * file belongs to, set only once it is complete, so a title never shows another
     * track's artwork (a quick stop, a process death in between).
     */
    private fun remember(pkg: String, title: String?, subtitle: String?, art: Bitmap?) {
        if (title == null) return
        val sameTrack = prefs.getString(PREF_LAST_PLAYER, null) == pkg &&
            prefs.getString(PREF_LAST_TITLE, null) == title &&
            prefs.getString(PREF_LAST_SUBTITLE, null) == subtitle
        // The artwork often comes after the title (Spotify: a placeholder first, the cover a
        // moment later): a new bitmap of the same track is kept too.
        val artKey = art?.let { System.identityHashCode(it) to it.generationId }
        if (sameTrack && artKey == lastArtKey) return
        lastArtKey = artKey
        val track = trackKey(pkg, title, subtitle)
        prefs.edit()
            .putString(PREF_LAST_PLAYER, pkg)
            .putString(PREF_LAST_TITLE, title)
            .putString(PREF_LAST_SUBTITLE, subtitle)
            .apply()
        // Scaled, written and cached off the main thread; the in-memory copy is taken only
        // if no newer artwork came meanwhile.
        cachedArt = null
        val source = art?.takeIf { !it.isRecycled }
        io.execute {
            val scaled = source?.let {
                val scale = minOf(1f, ART_MAX_PX.toFloat() / maxOf(it.width, it.height, 1))
                runCatching {
                    Bitmap.createScaledBitmap(
                        it,
                        maxOf(1, (it.width * scale).toInt()),
                        maxOf(1, (it.height * scale).toInt()),
                        true,
                    )
                }.getOrNull()
            }
            runCatching {
                if (scaled == null) {
                    prefs.edit().remove(PREF_LAST_ART_FOR).commit()
                    artFile.delete()
                } else {
                    val tmp = File(artFile.path + ".tmp")
                    tmp.outputStream().use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    if (!tmp.renameTo(artFile)) error("cannot replace $artFile")
                    // Newer tracks may have been written meanwhile: the executor runs in
                    // order, so the last write wins and names its own track.
                    prefs.edit().putString(PREF_LAST_ART_FOR, track).commit()
                }
            }.onFailure { Log.w(TAG, "cannot keep the artwork", it) }
            if (scaled != null) {
                main.post {
                    if (lastArtKey != artKey) return@post
                    cachedArt = track to scaled
                    // The session may be gone already: the remembered card gets its cover.
                    showArt(track, scaled)
                }
            }
        }
    }

    /**
     * No live session to show: the remembered track of the last player (play resumes it),
     * or, if no track is known, the plain empty state with "continue in", or, with no
     * player used yet, "open" the default music app ([fallbackState]). The artwork comes
     * from memory, or is read in the background and filled in.
     */
    private fun emptyState(): MediaState {
        val pkg = prefs.getString(PREF_LAST_PLAYER, null)
        if (pkg != null && !installed(pkg)) {
            // Uninstalled: forget it and its track.
            forget()
            return fallbackState()
        }
        if (pkg == null) return fallbackState()
        val title = prefs.getString(PREF_LAST_TITLE, null)
        if (title == null) return MediaState.Empty(pkg, appLabel(pkg))
        val subtitle = prefs.getString(PREF_LAST_SUBTITLE, null)
        val track = trackKey(pkg, title, subtitle)
        val art = cachedArt?.takeIf { it.first == track }?.second
        if (art == null && prefs.getString(PREF_LAST_ART_FOR, null) == track) loadArt(track)
        return MediaState.Playing(
            packageName = pkg,
            appLabel = appLabel(pkg),
            title = title,
            subtitle = subtitle,
            art = art,
            isPlaying = false,
            position = 0L,
            updateTime = SystemClock.elapsedRealtime(),
            speed = 0f,
            duration = 0L,
            canSkipPrevious = false,
            canSkipNext = false,
            resumable = true,
        )
    }

    private fun loadArt(track: String) {
        io.execute {
            if (prefs.getString(PREF_LAST_ART_FOR, null) != track) return@execute
            val bitmap = runCatching { BitmapFactory.decodeFile(artFile.path) }.getOrNull()
                ?: return@execute
            main.post {
                // A stopped repository (the car screen is gone) keeps nothing.
                if (!started) return@post
                cachedArt = track to bitmap
                showArt(track, bitmap)
            }
        }
    }

    // The remembered track on the card gets [bitmap] as its cover if it is still [track].
    private fun showArt(track: String, bitmap: Bitmap) {
        if (!started) return
        val shown = _state.value as? MediaState.Playing ?: return
        if (shown.resumable && shown.art == null &&
            trackKey(shown.packageName, shown.title, shown.subtitle) == track) {
            _state.value = shown.copy(art = bitmap)
        }
    }

    private fun forget() {
        prefs.edit()
            .remove(PREF_LAST_PLAYER)
            .remove(PREF_LAST_TITLE)
            .remove(PREF_LAST_SUBTITLE)
            .apply()
        cachedArt = null
        io.execute {
            prefs.edit().remove(PREF_LAST_ART_FOR).commit()
            artFile.delete()
        }
    }

    private fun trackKey(pkg: String, title: String?, subtitle: String?) =
        "$pkg\n$title\n$subtitle"

    private fun installed(pkg: String) =
        runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess

    private fun log(msg: String) = Log.i(TAG, "media: $msg")

    /** No player used yet: offer the default music app, if there is one. */
    private fun fallbackState(): MediaState.Empty {
        val pkg = defaultMusicApp() ?: return MediaState.Empty(null, null)
        return MediaState.Empty(pkg, appLabel(pkg), isFallback = true)
    }

    /**
     * The music app (CATEGORY_APP_MUSIC): the one the user picked as default, or the only
     * one installed. Several without a default (the resolver would ask): none.
     */
    private fun defaultMusicApp(): String? {
        val pm = context.packageManager
        val intent = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC)
        return runCatching {
            val packages =
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                    .map { it.activityInfo.packageName }
                    .distinct()
            // The resolver itself ("android") is never among the candidates.
            packages.singleOrNull()
                ?: pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo
                    ?.packageName
                    ?.takeIf { it in packages }
        }.onFailure { Log.w(TAG, "cannot resolve the music app", it) }
            .getOrNull()
            ?.takeIf { pm.getLaunchIntentForPackage(it) != null }
    }

    private fun appLabel(pkg: String): String =
        runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)

    private companion object {
        const val TAG = "CarMode"
        const val PREF_LAST_PLAYER = "last_player"
        const val PREF_LAST_TITLE = "last_media_title"
        const val PREF_LAST_SUBTITLE = "last_media_subtitle"
        const val PREF_LAST_ART_FOR = "last_media_art_for"
        const val ART_MAX_PX = 512
        // Resume: how long the player may take to start playing from its recent root before
        // the media key is tried, and how long the browser connection is then kept.
        const val RESUME_WAIT_MS = 4000L
        const val RESUME_KEEP_MS = 10000L
        const val MEDIA_KEY_ALLOWLIST_MS = 10000L
        // Writes the remembered artwork; one for the process (a repository per car screen).
        val io = Executors.newSingleThreadExecutor()
    }
}
