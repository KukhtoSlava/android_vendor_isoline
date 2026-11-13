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
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.isoline.carmode.CarModeController

/** What the media card shows: one player, or nothing (with the last player to continue in). */
sealed interface MediaState {
    /** Nothing to show; [lastPackage]/[lastLabel]: the player used last, if known. */
    data class Empty(val lastPackage: String?, val lastLabel: String?) : MediaState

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
    ) : MediaState
}

/**
 * The media session the car screen's card shows (step 18, plan section 3): of the active
 * sessions (MediaSessionManager, MEDIA_CONTENT_CONTROL), the one that plays, otherwise the
 * one active most recently. The player last shown is remembered for the empty state
 * ("continue in ..."). Main thread; [start] and [stop] with the car screen.
 */
class MediaRepository(context: Context) {
    private val context = context.applicationContext
    private val sessions = this.context.getSystemService(MediaSessionManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val prefs = CarModeController.prefs(this.context)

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
        controller = null
        _state.value = emptyState()
    }

    fun playPause() {
        val c = controller ?: return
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
        val c = controller ?: return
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
     * system would route a media key to. Its session, if it still has one (paused,
     * stopped), is told to play; otherwise the player is opened.
     */
    fun continueLast() {
        val pkg = (_state.value as? MediaState.Empty)?.lastPackage ?: return
        val session = activeSessions().firstOrNull { it.packageName == pkg }
        if (session != null) {
            session.transportControls.play()
        } else {
            launch(pkg)
        }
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

    // The list comes ordered by priority, most recently active first.
    private fun choose() {
        if (!started) return
        controller =
            active.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                ?: active.firstOrNull()
        refresh()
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
        if (prefs.getString(PREF_LAST_PLAYER, null) != c.packageName) {
            prefs.edit().putString(PREF_LAST_PLAYER, c.packageName).apply()
        }
        val actions = playback?.actions ?: 0L
        _state.value =
            MediaState.Playing(
                packageName = c.packageName,
                appLabel = label,
                title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                subtitle = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM),
                art = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                    ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON),
                isPlaying = playback?.state == PlaybackState.STATE_PLAYING,
                position = playback?.position ?: 0L,
                updateTime = playback?.lastPositionUpdateTime ?: SystemClock.elapsedRealtime(),
                speed = playback?.playbackSpeed ?: 0f,
                duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
                canSkipPrevious = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
                canSkipNext = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
            )
    }

    private fun emptyState(): MediaState.Empty {
        val pkg = prefs.getString(PREF_LAST_PLAYER, null)
            ?.takeIf { context.packageManager.getLaunchIntentForPackage(it) != null }
        return MediaState.Empty(pkg, pkg?.let { appLabel(it) })
    }

    private fun appLabel(pkg: String): String =
        runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)

    private companion object {
        const val TAG = "CarMode"
        const val PREF_LAST_PLAYER = "last_player"
    }
}
