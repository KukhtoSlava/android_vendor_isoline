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

package org.isoline.carmode

import android.app.StatusBarManager
import android.app.UiModeManager
import android.content.Context
import android.content.om.OverlayManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log

/**
 * Entering and leaving car mode (step 15). Car mode is Android's own (UiModeManager): with
 * config_enableCarDockHomeLaunch (IsolineCarModeOverlay) the system starts the CAR_DOCK
 * activity, CarHomeActivity, and Home leads there while the mode is on.
 *
 * While car mode is on, the navigation bar has three buttons (gestures go to the launcher's
 * own recents and home, past the car screen). This is not done as "switch on enter, put
 * back on exit": car mode can be turned on and off by others (a car dock, another app at a
 * higher priority, the system's notification, `cmd uimode`), the process can die anywhere
 * in between, and the user can change the navigation mode during car mode. Instead,
 * [reconcile] compares what is (car mode on or off, the navigation overlay enabled now)
 * with a small persistent record of what this app did, and brings the two in line. Every
 * occasion calls it: the car mode broadcasts and boot (CarModeReceiver), the tile, the
 * settings, the car screen.
 *
 * Record (per user, like the navigation overlay):
 *  - [PREF_PHASE] NONE: nothing done; SWITCHING: about to switch to buttons ([PREF_SAVED_NAV]
 *    holds the mode to come back to); INSTALLED: buttons are ours;
 *  - [PREF_USER_KEPT]: the user changed the navigation mode during this car mode — it is
 *    theirs, not switched again until car mode ends.
 */
object CarModeController {
    private const val TAG = "CarMode"
    const val PREFS_NAME = "carmode"
    const val PREF_ORIENTATION = "orientation"

    private const val PREF_PHASE = "nav_phase"
    private const val PREF_SAVED_NAV = "saved_nav_overlay"
    private const val PREF_USER_KEPT = "nav_user_kept"
    private const val PHASE_NONE = 0
    private const val PHASE_SWITCHING = 1
    private const val PHASE_INSTALLED = 2

    const val ORIENTATION_AUTO = "auto"
    const val ORIENTATION_LANDSCAPE = "landscape"
    const val ORIENTATION_PORTRAIT = "portrait"

    private const val NAV_CATEGORY = "com.android.internal.navigation_bar_mode"
    private const val NAV_3BUTTON = "com.android.internal.systemui.navbar.threebutton"

    // How long a caller waits for car mode to reach the requested state (UiModeManagerService
    // broadcasts and applies it asynchronously), and how often it looks.
    const val SETTLE_TIMEOUT_MS = 5000L
    private const val SETTLE_POLL_MS = 100L

    private val main = Handler(Looper.getMainLooper())

    fun isActive(context: Context): Boolean =
        uiMode(context).currentModeType == Configuration.UI_MODE_TYPE_CAR

    /**
     * Asks for car mode (the system brings up the car screen). The navigation bar follows
     * once the mode is on (see [reconcile]).
     */
    fun enter(context: Context, done: (() -> Unit)? = null) {
        Log.i(TAG, "entering car mode")
        uiMode(context).enableCarMode(UiModeManager.ENABLE_CAR_MODE_GO_CAR_HOME)
        reconcileWhen(context, wantActive = true, done)
    }

    /**
     * Withdraws this app's car mode request; the system goes to the regular home screen if
     * car mode really ends. It may not: another app or a car dock can hold it at a higher
     * priority, or the UI mode is locked. The navigation bar is put back only once car mode
     * is found off (see [reconcile]).
     */
    fun exit(context: Context, done: (() -> Unit)? = null) {
        Log.i(TAG, "leaving car mode")
        uiMode(context).disableCarMode(UiModeManager.DISABLE_CAR_MODE_GO_HOME)
        reconcileWhen(context, wantActive = false, done)
    }

    /** Closes the shade (tile clicks): the system starts the car screen or home itself. */
    fun collapseShade(context: Context) {
        runCatching { context.getSystemService(StatusBarManager::class.java)?.collapsePanels() }
            .onFailure { Log.w(TAG, "cannot collapse the shade", it) }
    }

    /**
     * Waits (main thread, bounded) until car mode is [wantActive], then reconciles; also
     * reconciles if it never gets there (another holder of car mode, a locked UI mode).
     * [done] runs afterwards (a broadcast receiver's goAsync result).
     */
    fun reconcileWhen(context: Context, wantActive: Boolean, done: (() -> Unit)? = null) {
        val app = context.applicationContext
        val deadline = SystemClock.uptimeMillis() + SETTLE_TIMEOUT_MS
        fun check() {
            if (isActive(app) != wantActive && SystemClock.uptimeMillis() < deadline) {
                main.postDelayed(::check, SETTLE_POLL_MS)
                return
            }
            try {
                reconcile(app)
            } finally {
                done?.invoke()
            }
        }
        main.post(::check)
    }

    /**
     * Brings the navigation bar in line with car mode for this user (see the class comment).
     * Idempotent; safe to call any time on the main thread.
     */
    fun reconcile(context: Context) {
        val prefs = prefs(context)
        val om = context.getSystemService(OverlayManager::class.java) ?: return
        val user = UserHandle.of(UserHandle.myUserId())
        val current = runCatching {
            om.getOverlayInfosForTarget("android", user)
                .firstOrNull { it.category == NAV_CATEGORY && it.isEnabled }?.packageName
        }.onFailure { Log.w(TAG, "cannot read the navigation mode", it) }.getOrElse { return }
        var phase = prefs.getInt(PREF_PHASE, PHASE_NONE)
        val saved = prefs.getString(PREF_SAVED_NAV, null)
        val active = isActive(context)

        // Died between storing and recording the switch, and the bar is not on buttons: the
        // switch never happened, or the user has changed the mode since. The two cannot be
        // told apart, so the current mode is taken as the user's for this car mode.
        if (phase == PHASE_SWITCHING && current != NAV_3BUTTON) {
            Log.i(TAG, "interrupted switch, keeping $current")
            keepUsersChoice(prefs)
            phase = PHASE_NONE
        }
        if (phase == PHASE_SWITCHING) {
            // Switched, the process died before it was recorded.
            if (!prefs.edit().putInt(PREF_PHASE, PHASE_INSTALLED).commit()) {
                Log.w(TAG, "cannot record the switch")
            }
            phase = PHASE_INSTALLED
        }

        if (active) {
            if (phase == PHASE_INSTALLED && current != NAV_3BUTTON) {
                // The user picked another mode during car mode: theirs from now on.
                Log.i(TAG, "navigation mode changed to $current during car mode, keeping it")
                keepUsersChoice(prefs)
                return
            }
            if (phase != PHASE_NONE || prefs.getBoolean(PREF_USER_KEPT, false)) return
            if (current == null || current == NAV_3BUTTON) return
            // Car mode is global, the navigation overlay is per user: only the user in front
            // gets buttons (the broadcasts reach every running user).
            // (UserManager.isUserForeground needs no cross-user permission, unlike
            // ActivityManager.getCurrentUser.)
            val um = context.getSystemService(android.os.UserManager::class.java)
            if (um?.isUserForeground != true) return
            val recorded = prefs.edit()
                .putString(PREF_SAVED_NAV, current)
                .putInt(PREF_PHASE, PHASE_SWITCHING)
                .commit()
            if (!recorded) {
                // Without a record the mode could not be put back: do not switch.
                Log.w(TAG, "cannot store the navigation mode, not switching to buttons")
                return
            }
            runCatching { om.setEnabledExclusiveInCategory(NAV_3BUTTON, user) }
                .onSuccess {
                    // If this is lost, SWITCHING with buttons on is recovered as INSTALLED.
                    if (!prefs.edit().putInt(PREF_PHASE, PHASE_INSTALLED).commit()) {
                        Log.w(TAG, "navigation bar: $current -> buttons, not recorded")
                    } else {
                        Log.i(TAG, "navigation bar: $current -> buttons")
                    }
                }
                .onFailure {
                    clear(prefs)
                    Log.w(TAG, "cannot switch the navigation bar to buttons", it)
                }
            return
        }

        // Car mode is off. A failed clear is retried by the next reconciliation while car
        // mode stays off (every occasion calls it).
        if (prefs.contains(PREF_USER_KEPT) && !prefs.edit().remove(PREF_USER_KEPT).commit()) {
            Log.w(TAG, "cannot clear the user's navigation choice")
        }
        if (phase != PHASE_INSTALLED) return
        if (current != NAV_3BUTTON || saved == null) {
            // The user changed it meanwhile (their choice stands), or nothing to go back to.
            clear(prefs)
            return
        }
        runCatching { om.setEnabledExclusiveInCategory(saved, user) }
            .onSuccess {
                clear(prefs)
                Log.i(TAG, "navigation bar: back to $saved")
            }
            .onFailure {
                // Kept for the next occasion unless the overlay is gone for good.
                val exists = runCatching { om.getOverlayInfo(saved, user) != null }
                    .getOrDefault(true)
                if (!exists) clear(prefs)
                Log.w(TAG, "cannot restore the navigation bar ($saved, exists=$exists)", it)
            }
    }

    /** requestedOrientation for the car screen, from the settings. */
    fun screenOrientation(context: Context): Int =
        when (prefs(context).getString(PREF_ORIENTATION, ORIENTATION_AUTO)) {
            ORIENTATION_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            ORIENTATION_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            // Follows the device and the user's rotation lock.
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        }

    private fun clear(prefs: android.content.SharedPreferences) {
        if (!prefs.edit().remove(PREF_SAVED_NAV).putInt(PREF_PHASE, PHASE_NONE).commit()) {
            Log.w(TAG, "cannot clear the navigation record")
        }
    }

    // One transaction: a crash between "cleared" and "user's choice" would switch back.
    private fun keepUsersChoice(prefs: android.content.SharedPreferences) {
        val ok = prefs.edit()
            .remove(PREF_SAVED_NAV)
            .putInt(PREF_PHASE, PHASE_NONE)
            .putBoolean(PREF_USER_KEPT, true)
            .commit()
        if (!ok) Log.w(TAG, "cannot record the user's navigation mode")
    }

    private fun uiMode(context: Context) = context.getSystemService(UiModeManager::class.java)

    fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
