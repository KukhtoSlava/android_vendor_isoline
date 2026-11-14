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

package org.isoline.carmode.apps

import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import java.text.Collator
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One launcher entry: an activity of an app for a user (work profile apps carry a badge). */
data class AppEntry(
    val component: ComponentName,
    val user: UserHandle,
    val label: String,
    val icon: Bitmap,
)

/**
 * The apps list of the car screen's sheet (step 19, plan section 3): launcher activities
 * of the user and their profiles (LauncherApps), alphabetical, with badged icons rendered
 * once and kept in memory. Not Launcher3's model: this is another process. Kept up to date
 * by LauncherApps callbacks while [start]ed; loading runs off the main thread.
 */
class AppCatalog(context: Context) {
    private val context = context.applicationContext
    private val launcherApps = this.context.getSystemService(LauncherApps::class.java)
    private val users = this.context.getSystemService(UserManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor()
    // Rendered icons by component and user; touched only on the loader thread.
    private val icons = HashMap<Pair<ComponentName, UserHandle>, Bitmap>()

    private val _apps = MutableStateFlow<List<AppEntry>>(emptyList())
    val apps: StateFlow<List<AppEntry>> = _apps

    private var started = false
    // Loads requested before the current one finished are folded into one more load.
    private var loadSeq = 0

    private val callback =
        object : LauncherApps.Callback() {
            override fun onPackageRemoved(packageName: String, user: UserHandle) =
                reload(packageName)

            override fun onPackageAdded(packageName: String, user: UserHandle) =
                reload(packageName)

            override fun onPackageChanged(packageName: String, user: UserHandle) =
                reload(packageName)

            override fun onPackagesAvailable(
                packageNames: Array<out String>, user: UserHandle, replacing: Boolean,
            ) = reload(*packageNames)

            override fun onPackagesUnavailable(
                packageNames: Array<out String>, user: UserHandle, replacing: Boolean,
            ) = reload(*packageNames)
        }

    fun start() {
        if (started) return
        started = true
        launcherApps.registerCallback(callback, main)
        reload()
    }

    fun stop() {
        if (!started) return
        started = false
        launcherApps.unregisterCallback(callback)
        loadSeq++
    }

    /** Everything again (locale, density changed): labels, order, icons. */
    fun refresh() {
        if (!started) return
        val seq = ++loadSeq
        loader.execute {
            icons.clear()
            val list = runCatching { load() }
                .onFailure { Log.w(TAG, "cannot list the apps", it) }
                .getOrNull() ?: return@execute
            main.post { if (seq == loadSeq && started) _apps.value = list }
        }
    }

    fun destroy() {
        stop()
        loader.shutdownNow()
    }

    // Main thread. [changed]: packages whose icons must be rendered again.
    private fun reload(vararg changed: String) {
        if (!started) return
        val seq = ++loadSeq
        val changedSet = changed.toSet()
        loader.execute {
            if (changedSet.isNotEmpty()) icons.keys.removeAll { it.first.packageName in changedSet }
            val list = runCatching { load() }
                .onFailure { Log.w(TAG, "cannot list the apps", it) }
                .getOrNull() ?: return@execute
            main.post { if (seq == loadSeq && started) _apps.value = list }
        }
    }

    // Loader thread.
    private fun load(): List<AppEntry> {
        val size = (ICON_DP * context.resources.displayMetrics.density).toInt()
        val collator = Collator.getInstance()
        val seen = HashSet<Pair<ComponentName, UserHandle>>()
        return users.userProfiles
            .flatMap { user -> launcherApps.getActivityList(null, user) }
            .mapNotNull { info ->
                val key = info.componentName to info.user
                if (!seen.add(key)) return@mapNotNull null
                val icon = icons.getOrPut(key) {
                    val drawable = info.getBadgedIcon(0)
                    Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
                        val canvas = Canvas(it)
                        drawable.setBounds(0, 0, size, size)
                        drawable.draw(canvas)
                    }
                }
                AppEntry(info.componentName, info.user, info.label.toString(), icon)
            }
            .sortedWith { a, b -> collator.compare(a.label, b.label) }
            .also { list ->
                // Icons of apps that are gone.
                val keep = list.map { it.component to it.user }.toSet()
                icons.keys.retainAll(keep)
            }
    }

    /** Starts the app's launcher activity (full screen over the car screen). */
    fun launch(app: AppEntry) {
        runCatching { launcherApps.startMainActivity(app.component, app.user, null, null) }
            .onFailure { Log.w(TAG, "cannot start ${app.component}", it) }
    }

    private companion object {
        const val TAG = "CarMode"
        // The icon size in the all-apps screen (AppsSheet).
        const val ICON_DP = 72
    }
}
