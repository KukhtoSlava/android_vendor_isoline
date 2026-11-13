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

import android.os.Bundle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.android.settingslib.collapsingtoolbar.CollapsingToolbarBaseActivity
import com.android.settingslib.widget.MainSwitchPreference

/**
 * Car mode settings (step 15): from the app's icon in the apps list and from a long press
 * on the tile. On/off, the navigator for the map slot (only one the user picks here goes
 * into the slot, see NavAppResolver), the car screen's orientation.
 */
class SettingsActivity : CollapsingToolbarBaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(
                    com.android.settingslib.collapsingtoolbar.R.id.content_frame,
                    SettingsFragment(),
                )
                .commit()
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private lateinit var enabled: MainSwitchPreference
        private lateinit var navigator: ListPreference

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.sharedPreferencesName = CarModeController.PREFS_NAME
            setPreferencesFromResource(R.xml.car_mode_settings, rootKey)
            enabled = findPreference(KEY_ENABLED)!!
            navigator = findPreference(KEY_NAVIGATOR)!!
            // The switch shows what car mode is, not what was asked: another holder can keep
            // it on, a locked UI mode can refuse it. Not accepted here; refreshed once car
            // mode has settled.
            enabled.setOnPreferenceChangeListener { _, value ->
                val ctx = requireContext()
                val refresh = { if (isAdded) enabled.isChecked = CarModeController.isActive(ctx) }
                if (value as Boolean) {
                    if (NavAppResolver.current(ctx) == null) {
                        // Nothing would go into the map slot: choose first.
                        navigator.performClick()
                        return@setOnPreferenceChangeListener false
                    }
                    CarModeController.enter(ctx, refresh)
                } else {
                    CarModeController.exit(ctx, refresh)
                }
                false
            }
            // Not stored by the preference: NavAppResolver keeps the choice with the app's
            // signing certificates.
            navigator.setOnPreferenceChangeListener { _, value ->
                NavAppResolver.choose(requireContext(), value as String)
                updateNavigator()
                false
            }
            findPreference<ListPreference>(CarModeController.PREF_ORIENTATION)!!
                .summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
        }

        override fun onResume() {
            super.onResume()
            CarModeController.reconcile(requireContext())
            enabled.isChecked = CarModeController.isActive(requireContext())
            updateNavigator()
        }

        private fun updateNavigator() {
            val ctx = requireContext()
            val pm = ctx.packageManager
            val candidates = NavAppResolver.candidates(ctx)
            navigator.entries = candidates
                .map { pkg ->
                    runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)) }
                        .getOrDefault(pkg)
                }
                .toTypedArray()
            navigator.entryValues = candidates.toTypedArray()
            val chosen = NavAppResolver.current(ctx)
            navigator.value = chosen
            navigator.isEnabled = candidates.isNotEmpty()
            navigator.summary = when {
                candidates.isEmpty() -> getString(R.string.navigator_none_installed)
                chosen == null -> getString(R.string.navigator_not_chosen)
                else -> navigator.entry
            }
        }

        private companion object {
            const val KEY_ENABLED = "enabled"
            const val KEY_NAVIGATOR = "navigator"
        }
    }
}
