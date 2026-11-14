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

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.security.MessageDigest

/**
 * Which app goes into the map slot: only the navigator the user chose. An Android Auto
 * navigation service (androidx.car.app.CarAppService with the NAVIGATION category, the rule
 * CarMapService in SystemUI enforces) is how navigators are found, not proof: any app can
 * declare such a filter. So nothing goes into the slot by discovery alone — an app that
 * declares the filter only becomes a candidate the user can pick (car mode settings, step
 * 15; until then the debug `start:<pkg>` command).
 */
object NavAppResolver {
    private const val PREFS = "carmode"
    private const val PREF_NAV = "nav_package"
    // Signing certificates of the chosen package when it was chosen: the choice is of that
    // app, not of whatever later comes under its name.
    private const val PREF_NAV_CERT = "nav_cert"

    private const val CAR_APP_SERVICE = "androidx.car.app.CarAppService"
    private const val CAR_APP_NAVIGATION = "androidx.car.app.category.NAVIGATION"

    // Test hook (userdebug/eng only), same as CarMapService's: any app counts as a navigator.
    private const val PROP_ANY_APP = "debug.isoline.carmap.any_app"

    /**
     * The chosen navigator, if it is still the same app (same signing certificates) and
     * still a navigator. A choice whose app is gone or signed differently now (uninstalled,
     * another app installed under the name) is dropped: the user has to choose again.
     */
    fun chosen(context: Context): String? {
        val prefs = prefs(context)
        val pkg = prefs.getString(PREF_NAV, null) ?: return null
        val cert = prefs.getString(PREF_NAV_CERT, null)
        if (cert == null || cert != certDigest(context, pkg)) {
            prefs.edit().remove(PREF_NAV).remove(PREF_NAV_CERT).apply()
            return null
        }
        return pkg.takeIf { isNavigator(context, it) }
    }

    fun isNavigator(context: Context, pkg: String): Boolean {
        if (context.packageManager.getLaunchIntentForPackage(pkg) == null) return false
        if (android.os.Build.TYPE != "user" &&
            android.os.SystemProperties.getBoolean(PROP_ANY_APP, false)) {
            return true
        }
        val query = Intent(CAR_APP_SERVICE).addCategory(CAR_APP_NAVIGATION).setPackage(pkg)
        return context.packageManager.queryIntentServices(query, 0).isNotEmpty()
    }

    fun choose(context: Context, pkg: String) {
        val cert = certDigest(context, pkg) ?: return
        prefs(context).edit().putString(PREF_NAV, pkg).putString(PREF_NAV_CERT, cert).apply()
    }

    // SHA-256 of the package's current signing certificates, sorted; null when it is not
    // installed. A rotated signing key counts as another app (the user chooses again).
    private fun certDigest(context: Context, pkg: String): String? {
        val info = try {
            context.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        } catch (e: PackageManager.NameNotFoundException) {
            return null
        }
        val signers = info.signingInfo?.apkContentsSigners ?: return null
        if (signers.isEmpty()) return null
        return signers
            .map { sig ->
                MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            }
            .sorted()
            .joinToString(",")
    }

    /** The navigator to show: the one the user chose (still installed, still a navigator). */
    fun current(context: Context): String? = chosen(context)

    /** Installed navigators the user can choose from, without duplicates and this app. */
    fun candidates(context: Context): List<String> {
        val pm = context.packageManager
        return pm.queryIntentServices(Intent(CAR_APP_SERVICE).addCategory(CAR_APP_NAVIGATION), 0)
            .map { it.serviceInfo.packageName }
            .distinct()
            .filter { it != context.packageName && pm.getLaunchIntentForPackage(it) != null }
    }

    /**
     * Calls [onChange] (main thread) whenever the chosen navigator changes. The returned
     * listener must be kept by the caller (SharedPreferences holds it weakly) and passed to
     * [unlisten].
     */
    fun listen(context: Context, onChange: () -> Unit) =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == PREF_NAV) onChange()
        }.also { prefs(context).registerOnSharedPreferenceChangeListener(it) }

    fun unlisten(
        context: Context,
        listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener,
    ) = prefs(context).unregisterOnSharedPreferenceChangeListener(listener)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
