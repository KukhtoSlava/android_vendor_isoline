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

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * The car mode tile (step 15). Not in the shade by default: the user adds and places it in
 * the shade editor. Tap turns car mode on or off; a long press opens the settings
 * (SettingsActivity handles ACTION_QS_TILE_PREFERENCES). Not an active tile: it reads car
 * mode whenever the shade shows it, and CarModeReceiver updates it while it is shown.
 */
class CarModeTileService : TileService() {
    override fun onStartListening() {
        live = this
        CarModeController.reconcile(this)
        update()
    }

    override fun onStopListening() {
        if (live === this) live = null
    }

    override fun onDestroy() {
        if (live === this) live = null
        super.onDestroy()
    }

    override fun onTileAdded() = update()

    override fun onClick() {
        val active = CarModeController.isActive(this)
        if (!active && NavAppResolver.current(this) == null) {
            // Nothing would go into the map slot: choose a navigator first.
            collapseTo(Intent(this, SettingsActivity::class.java))
            return
        }
        // The system starts the car screen, or the home screen if car mode really ends
        // (another holder can keep it on): only the shade is closed here.
        if (active) CarModeController.exit(this) else CarModeController.enter(this)
        CarModeController.collapseShade(this)
        update()
    }

    private fun collapseTo(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivityAndCollapse(
            PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        )
    }

    // Main thread.
    private fun update() {
        val tile = qsTile ?: return
        tile.state = if (CarModeController.isActive(this)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    companion object {
        // The listening instance (main thread), if any.
        private var live: CarModeTileService? = null

        /**
         * Car mode changed (CarModeReceiver, main thread). The tile reads the state each time
         * the shade shows it (not an active tile); a shade open right now gets it directly.
         */
        fun refresh() {
            live?.update()
        }
    }
}
