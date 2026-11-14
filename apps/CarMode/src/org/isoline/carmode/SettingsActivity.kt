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
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import com.android.settingslib.collapsingtoolbar.CollapsingToolbarBaseActivity
import com.android.settingslib.widget.MainSwitchPreference
import com.android.settingslib.widget.SelectorWithWidgetPreference

/**
 * Car mode settings (step 15): from the app's icon in the apps list and from a long press
 * on the tile. On/off, the navigator for the map slot (only one the user picks here goes
 * into the slot, see NavAppResolver), the car screen's orientation. The navigators are
 * rows with their icons and radio buttons right on the page (step 20).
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
        private lateinit var navigators: PreferenceCategory

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.sharedPreferencesName = CarModeController.PREFS_NAME
            setPreferencesFromResource(R.xml.car_mode_settings, rootKey)
            enabled = findPreference(KEY_ENABLED)!!
            navigators = findPreference(KEY_NAVIGATOR)!!
            // The switch shows what car mode is, not what was asked: another holder can keep
            // it on, a locked UI mode can refuse it. Not accepted here; refreshed once car
            // mode has settled.
            enabled.setOnPreferenceChangeListener { _, value ->
                val ctx = requireContext()
                val refresh = { if (isAdded) enabled.isChecked = CarModeController.isActive(ctx) }
                if (value as Boolean) {
                    if (NavAppResolver.current(ctx) == null) {
                        // Nothing would go into the map slot. The only navigator installed is
                        // the choice; with several (or none) the user picks first.
                        val candidates = NavAppResolver.candidates(ctx)
                        if (candidates.size != 1) {
                            scrollToPreference(navigators)
                            return@setOnPreferenceChangeListener false
                        }
                        NavAppResolver.choose(ctx, candidates.single())
                        updateNavigators()
                    }
                    CarModeController.enter(ctx, refresh)
                } else {
                    CarModeController.exit(ctx, refresh)
                }
                false
            }
            findPreference<ListPreference>(CarModeController.PREF_ORIENTATION)!!
                .summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
        }

        override fun onResume() {
            super.onResume()
            CarModeController.reconcile(requireContext())
            enabled.isChecked = CarModeController.isActive(requireContext())
            updateNavigators()
        }

        /** One row per navigator; a status row when none is installed or chosen. */
        private fun updateNavigators() {
            val ctx = requireContext()
            val pm = ctx.packageManager
            val candidates = NavAppResolver.candidates(ctx)
            val chosen = NavAppResolver.current(ctx)
            navigators.removeAll()
            for (pkg in candidates) {
                val app = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
                navigators.addPreference(
                    SelectorWithWidgetPreference(ctx).apply {
                        key = "$KEY_NAVIGATOR:$pkg"
                        isPersistent = false
                        title = app?.let { pm.getApplicationLabel(it) } ?: pkg
                        icon = app?.let { pm.getApplicationIcon(it) }
                        isChecked = pkg == chosen
                        // Not stored by the preference: NavAppResolver keeps the choice with
                        // the app's signing certificates.
                        setOnClickListener {
                            NavAppResolver.choose(ctx, pkg)
                            updateNavigators()
                        }
                    }
                )
            }
            val status = when {
                candidates.isEmpty() -> R.string.navigator_none_installed
                chosen == null -> R.string.navigator_not_chosen
                else -> null
            }
            if (status != null) {
                navigators.addPreference(
                    Preference(ctx).apply {
                        key = "$KEY_NAVIGATOR:status"
                        isPersistent = false
                        isSelectable = false
                        summary = getString(status)
                    }
                )
            }
        }

        private companion object {
            const val KEY_ENABLED = "enabled"
            const val KEY_NAVIGATOR = "navigator"
        }
    }
}
