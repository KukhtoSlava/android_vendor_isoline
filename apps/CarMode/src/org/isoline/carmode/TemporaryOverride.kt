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

import android.content.SharedPreferences
import android.util.Log

/**
 * A user setting that car mode holds at [target] while it is on and gives back afterwards:
 * the navigation bar mode (buttons), notification bubbles (off). [reconcile] compares what
 * the setting is now with a persistent record of what car mode did and brings the two in
 * line; it is idempotent, so it can run on every occasion (see CarModeController), and it
 * survives process death at any point.
 *
 * Record (in [prefs], keys prefixed with [key] unless given):
 *  - phase NONE: nothing done; SWITCHING: about to set [target] (saved value stored);
 *    INSTALLED: [target] is car mode's;
 *  - saved: the value to give back;
 *  - kept: the user changed the setting during this car mode — theirs, not touched again
 *    until car mode ends.
 *
 * Rules:
 *  - car mode on, setting not at [target], nothing done, [mayApply] → store the value, set
 *    [target] (not without a stored record: it could not be given back);
 *  - car mode on, ours, but the setting moved away from [target] → the user's choice;
 *  - car mode off, ours and still at [target] → give back the saved value; on failure the
 *    record stays for the next occasion, unless the saved value cannot be used any more
 *    ([stillValid]); moved away meanwhile → the user's choice stands;
 *  - interrupted at SWITCHING: at [target] → the switch happened, record it; not at
 *    [target] → "not switched yet" and "the user changed it" cannot be told apart, the
 *    current value is taken as the user's.
 *
 * All calls on the main thread.
 */
class TemporaryOverride(
    private val prefs: SharedPreferences,
    private val key: String,
    private val target: String,
    /** The current value; null = unknown (nothing is done). */
    private val read: () -> String?,
    /** Sets a value; false when it failed. */
    private val write: (String) -> Boolean,
    /** Whether a saved value can still be set (e.g. its overlay still exists). */
    private val stillValid: (String) -> Boolean = { true },
    // Record keys; given explicitly where a record from an earlier version must still be
    // read (the navigation bar's, step 15).
    private val phaseKey: String = "${key}_phase",
    private val savedKey: String = "${key}_saved",
    private val keptKey: String = "${key}_kept",
) {
    /** Brings the setting in line with car mode ([active]); [mayApply]: may set [target] now. */
    fun reconcile(active: Boolean, mayApply: Boolean) {
        val current = read() ?: return
        var phase = prefs.getInt(phaseKey, PHASE_NONE)
        val saved = prefs.getString(savedKey, null)

        if (phase == PHASE_SWITCHING && current != target) {
            Log.i(TAG, "$key: interrupted switch, keeping $current")
            keepUsersChoice()
            phase = PHASE_NONE
        }
        if (phase == PHASE_SWITCHING) {
            // Switched, the process died before it was recorded.
            commitOrLog(prefs.edit().putInt(phaseKey, PHASE_INSTALLED), "record the switch")
            phase = PHASE_INSTALLED
        }

        if (active) {
            if (phase == PHASE_INSTALLED && current != target) {
                Log.i(TAG, "$key: changed to $current during car mode, keeping it")
                keepUsersChoice()
                return
            }
            if (phase != PHASE_NONE || prefs.getBoolean(keptKey, false)) return
            if (current == target || !mayApply) return
            val recorded = prefs.edit()
                .putString(savedKey, current)
                .putInt(phaseKey, PHASE_SWITCHING)
                .commit()
            if (!recorded) {
                Log.w(TAG, "$key: cannot store $current, not switching")
                return
            }
            if (write(target)) {
                // If this is lost, SWITCHING at the target is recovered as INSTALLED.
                commitOrLog(prefs.edit().putInt(phaseKey, PHASE_INSTALLED), "record the switch")
                Log.i(TAG, "$key: $current -> $target")
            } else {
                clear()
                Log.w(TAG, "$key: cannot set $target")
            }
            return
        }

        // Car mode is off. A failed clear is retried by the next reconciliation.
        if (prefs.contains(keptKey)) commitOrLog(prefs.edit().remove(keptKey), "clear kept")
        if (phase != PHASE_INSTALLED) return
        if (current != target || saved == null) {
            // Changed meanwhile (the user's choice stands), or nothing to give back.
            clear()
            return
        }
        if (write(saved)) {
            clear()
            Log.i(TAG, "$key: back to $saved")
        } else {
            val valid = stillValid(saved)
            if (!valid) clear()
            Log.w(TAG, "$key: cannot give back $saved (still valid: $valid)")
        }
    }

    private fun clear() =
        commitOrLog(prefs.edit().remove(savedKey).putInt(phaseKey, PHASE_NONE), "clear")

    // One transaction: a crash between "cleared" and "user's choice" would switch back.
    private fun keepUsersChoice() = commitOrLog(
        prefs.edit().remove(savedKey).putInt(phaseKey, PHASE_NONE).putBoolean(keptKey, true),
        "record the user's choice",
    )

    private fun commitOrLog(editor: SharedPreferences.Editor, what: String) {
        if (!editor.commit()) Log.w(TAG, "$key: cannot $what")
    }

    private companion object {
        const val TAG = "CarMode"
        const val PHASE_NONE = 0
        const val PHASE_SWITCHING = 1
        const val PHASE_INSTALLED = 2
    }
}
