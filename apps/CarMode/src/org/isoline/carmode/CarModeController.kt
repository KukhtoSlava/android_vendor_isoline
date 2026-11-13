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
import android.provider.Settings
import android.util.Log

/**
 * Entering and leaving car mode (step 15). Car mode is Android's own (UiModeManager): with
 * config_enableCarDockHomeLaunch (IsolineCarModeOverlay) the system starts the CAR_DOCK
 * activity, CarHomeActivity, and Home leads there while the mode is on.
 *
 * While car mode is on (steps 15, 16): the navigation bar has three buttons (gestures go
 * to the launcher's own recents and home, past the car screen) with car mode icons;
 * notification bubbles are off (they would float over the map). This is not done as
 * "switch on enter, put back on exit": car mode can be turned on and off by others (a car
 * dock, another app at a higher priority, the system's notification, `cmd uimode`), the
 * process can die anywhere in between, and the user can change a setting during car mode.
 * Instead, [reconcile] compares what is with a small persistent record of what this app did
 * and brings the two in line (TemporaryOverride). Every occasion calls it: the car mode
 * broadcasts and boot (CarModeReceiver), the tile, the settings, the car screen.
 */
object CarModeController {
    private const val TAG = "CarMode"
    const val PREFS_NAME = "carmode"
    const val PREF_ORIENTATION = "orientation"

    const val ORIENTATION_AUTO = "auto"
    const val ORIENTATION_LANDSCAPE = "landscape"
    const val ORIENTATION_PORTRAIT = "portrait"

    private const val NAV_CATEGORY = "com.android.internal.navigation_bar_mode"
    private const val NAV_3BUTTON = "com.android.internal.systemui.navbar.threebutton"
    private const val NAV_ICONS_OVERLAY = "org.isoline.overlay.carmode.navicons"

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
     * Brings the user's settings in line with car mode (see the class comment): navigation
     * bar on buttons with car mode icons, notification bubbles off. Idempotent; safe to call
     * any time on the main thread.
     */
    fun reconcile(context: Context) {
        val prefs = prefs(context)
        val om = context.getSystemService(OverlayManager::class.java) ?: return
        val user = UserHandle.of(UserHandle.myUserId())
        val active = isActive(context)
        // Car mode is global, the settings are per user: only the user in front gets them
        // (the broadcasts reach every running user); giving back works for any user.
        // (UserManager.isUserForeground needs no cross-user permission, unlike
        // ActivityManager.getCurrentUser.)
        val foreground =
            context.getSystemService(android.os.UserManager::class.java)?.isUserForeground == true

        // Icons first: the navigation bar reads them when it switches to buttons.
        if (active) setIcons(om, user, true)

        TemporaryOverride(
            prefs, "nav", NAV_3BUTTON,
            read = {
                runCatching {
                    om.getOverlayInfosForTarget("android", user)
                        .firstOrNull { it.category == NAV_CATEGORY && it.isEnabled }?.packageName
                }.onFailure { Log.w(TAG, "cannot read the navigation mode", it) }.getOrNull()
            },
            write = { pkg ->
                runCatching { om.setEnabledExclusiveInCategory(pkg, user) }
                    .onFailure { Log.w(TAG, "cannot set the navigation mode $pkg", it) }
                    .isSuccess
            },
            stillValid = { pkg ->
                runCatching { om.getOverlayInfo(pkg, user) != null }.getOrDefault(true)
            },
            // The keys of step 15: a record written by it is still given back.
            phaseKey = "nav_phase",
            savedKey = "saved_nav_overlay",
            keptKey = "nav_user_kept",
        ).reconcile(active, foreground)

        // Notification bubbles: the global switch NotificationManagerService reads.
        val resolver = context.contentResolver
        TemporaryOverride(
            prefs, "bubbles", "0",
            read = {
                Settings.Secure.getInt(resolver, Settings.Secure.NOTIFICATION_BUBBLES, 1)
                    .toString()
            },
            write = { value ->
                runCatching {
                    Settings.Secure.putInt(
                        resolver, Settings.Secure.NOTIFICATION_BUBBLES, value.toInt())
                }.onFailure { Log.w(TAG, "cannot set notification bubbles", it) }
                    .getOrDefault(false)
            },
        ).reconcile(active, foreground)

        if (!active) setIcons(om, user, false)
    }

    // The car mode icons of the navigation bar (IsolineCarModeNavIconsOverlay): on exactly
    // while car mode is on, for any user (they only show with buttons anyway).
    private fun setIcons(om: OverlayManager, user: UserHandle, enabled: Boolean) {
        val info = runCatching { om.getOverlayInfo(NAV_ICONS_OVERLAY, user) }.getOrNull()
        if (info == null || info.isEnabled == enabled) return
        runCatching { om.setEnabled(NAV_ICONS_OVERLAY, enabled, user) }
            .onSuccess { Log.i(TAG, "car mode navigation icons: $enabled") }
            .onFailure { Log.w(TAG, "cannot switch the navigation icons", it) }
    }

    /** requestedOrientation for the car screen, from the settings. */
    fun screenOrientation(context: Context): Int =
        when (prefs(context).getString(PREF_ORIENTATION, ORIENTATION_AUTO)) {
            ORIENTATION_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            ORIENTATION_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            // Follows the device and the user's rotation lock.
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        }

    private fun uiMode(context: Context) = context.getSystemService(UiModeManager::class.java)

    fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
