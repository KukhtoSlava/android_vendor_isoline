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

import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.service.quicksettings.TileService
import android.util.Log

/**
 * Car mode turned on or off, by whoever (the tile, the settings, a car dock, another app,
 * the system's "car mode" notification): the navigation bar is brought in line
 * (CarModeController.reconcile). UiModeManager sends
 * ACTION_ENTER/EXIT_CAR_MODE_PRIORITIZED only to holders of HANDLE_CAR_MODE_CHANGES; they reach
 * this manifest receiver with the app in the background because sysconfig-isoline-carmode.xml
 * exempts them from the implicit broadcast limits. Car mode does not survive a reboot, while
 * the navigation overlay does: reconciled on boot too. The tile is refreshed on every
 * change.
 */
class CarModeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "${intent.action}")
        // UiModeManagerService sends the car mode broadcasts before it applies the new mode
        // (currentModeType still reports the old one): wait (bounded) until it shows, then
        // reconcile. An exit of one holder can leave car mode on (another holder): the
        // reconciliation goes by what is, not by the broadcast.
        val wantActive = when (intent.action) {
            UiModeManager.ACTION_ENTER_CAR_MODE_PRIORITIZED -> true
            UiModeManager.ACTION_EXIT_CAR_MODE_PRIORITIZED -> false
            else -> CarModeController.isActive(context)
        }
        val result = goAsync()
        CarModeController.reconcileWhen(context, wantActive) {
            TileService.requestListeningState(
                context, ComponentName(context, CarModeTileService::class.java))
            result.finish()
        }
    }

    private companion object {
        const val TAG = "CarMode"
    }
}
