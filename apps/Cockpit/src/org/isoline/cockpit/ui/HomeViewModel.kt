package org.isoline.cockpit.ui

import android.app.Application
import android.app.WallpaperManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import org.isoline.cockpit.data.AppInfo
import org.isoline.cockpit.data.AppRepository
import org.isoline.cockpit.data.IconFilter
import org.isoline.cockpit.data.IconShape
import org.isoline.cockpit.data.IconSize
import org.isoline.cockpit.data.LauncherPreferences
import org.isoline.cockpit.data.LauncherSettings
import org.isoline.cockpit.data.WallpaperTheme
import org.isoline.cockpit.data.LayoutMode
import org.isoline.cockpit.data.PackageDetails
import org.isoline.cockpit.data.SystemStats
import org.isoline.cockpit.data.WidgetPlacement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Holds the launcher's state: the installed apps plus the user's hidden/favorite
 * choices (persisted via [LauncherPreferences]). All mutations are fire-and-forget
 * into DataStore; the exposed [StateFlow]s update reactively.
 */
class HomeViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = AppRepository(application)
    private val preferences = LauncherPreferences(application)

    private val _apps = MutableStateFlow<List<AppInfo>>(emptyList())
    /** Every launchable app (including hidden ones — the drawer filters those). */
    val apps: StateFlow<List<AppInfo>> = _apps.asStateFlow()

    private val _isDarkTheme = MutableStateFlow(false)
    /**
     * The live system dark/light state. Pushed from the Activity (onCreate /
     * onConfigurationChanged / onResume) rather than read via Compose's
     * `isSystemInDarkTheme()`, because a theme flip from the QS shade while the
     * launcher is backgrounded does not reliably trigger a Compose recomposition -
     * but the Activity always sees it by the time it resumes.
     */
    val isDarkTheme: StateFlow<Boolean> = _isDarkTheme.asStateFlow()

    val hiddenPackages: StateFlow<Set<String>> = preferences.hiddenApps
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    val favoritePackages: StateFlow<Set<String>> = preferences.favoriteApps
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Favorites resolved to [AppInfo] and kept in pin order, for the home dock. */
    val favoriteApps: StateFlow<List<AppInfo>> =
        combine(_apps, preferences.favoriteApps) { apps, favorites ->
            favorites.mapNotNull { pkg -> apps.firstOrNull { it.packageName == pkg } }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The 5 most recently launched apps, resolved to [AppInfo], most-recent first. */
    val recentApps: StateFlow<List<AppInfo>> =
        combine(_apps, preferences.recentApps) { apps, recents ->
            recents.mapNotNull { pkg -> apps.firstOrNull { it.packageName == pkg } }.take(5)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Appearance settings (grid, icon filter, theme). */
    val settings: StateFlow<LauncherSettings> = preferences.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LauncherSettings())

    /** Per-widget home placement (position + scale). */
    val widgetLayout: StateFlow<Map<String, WidgetPlacement>> = preferences.widgetLayout
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch { _apps.value = repository.loadApps() }
    }

    fun launch(packageName: String) {
        repository.launchApp(packageName)
        viewModelScope.launch { preferences.pushRecent(packageName) }
    }

    fun openAppInfo(packageName: String) = repository.openAppInfo(packageName)

    fun setHidden(packageNames: Collection<String>, hidden: Boolean) {
        viewModelScope.launch { preferences.setHidden(packageNames, hidden) }
    }

    fun setHidden(packageName: String, hidden: Boolean) =
        setHidden(listOf(packageName), hidden)

    fun toggleFavorite(packageName: String) {
        viewModelScope.launch { preferences.toggleFavorite(packageName) }
    }

    fun launchActivity(packageName: String, className: String): Boolean =
        repository.launchActivity(packageName, className)

    fun openSettings(action: String): Boolean = repository.openSettings(action)

    /** Opens the OS "Default Home app" picker (see [AppRepository.openHomeSettings]). */
    fun openHomeSettings(): Boolean = repository.openHomeSettings()

    suspend fun inspectPackage(packageName: String): PackageDetails? =
        repository.inspectPackage(packageName)

    suspend fun shareApk(packageName: String): Boolean = repository.shareApk(packageName)

    // --- Appearance settings ---

    fun setLayout(mode: LayoutMode) { viewModelScope.launch { preferences.setLayout(mode) } }
    fun setColumns(columns: Int) { viewModelScope.launch { preferences.setColumns(columns) } }
    fun setIconSize(size: IconSize) { viewModelScope.launch { preferences.setIconSize(size) } }
    fun setIconFilter(filter: IconFilter) { viewModelScope.launch { preferences.setIconFilter(filter) } }
    fun setIconShape(shape: IconShape) { viewModelScope.launch { preferences.setIconShape(shape) } }
    fun setShowStatusWidget(show: Boolean) { viewModelScope.launch { preferences.setShowStatusWidget(show) } }
    fun setWidgetPlacement(id: String, placement: WidgetPlacement) {
        viewModelScope.launch { preferences.setWidgetPlacement(id, placement) }
    }
    fun removeWidgetPlacement(id: String) { viewModelScope.launch { preferences.removeWidgetPlacement(id) } }
    fun resetWidgetLayout() { viewModelScope.launch { preferences.resetWidgetLayout() } }

    fun systemStats(): SystemStats = repository.readSystemStats()

    // --- Wallpaper ---
    //
    // Two layers:
    //  1. The home screen draws the bundled art itself (HomeScreen's Image),
    //     keyed on [isDarkTheme] - an instant swap on a theme change.
    //  2. Cockpit also sets the same art as the real wallpaper via WallpaperManager:
    //     home always, lock too when [LauncherSettings.autoThemeWallpaperLock].
    // [LauncherSettings.autoThemeWallpaper] gates both.
    //
    // Ownership: after each change of its own, Cockpit records the wallpaper ids.
    // If the ids differ later, someone else (the user, in the system picker or
    // another app) set a wallpaper: auto mode turns off and that wallpaper stays.
    // "Reset to Isoline wallpaper" turns it back on.
    //
    // On the very first run there is no record yet. A wallpaper that was never set
    // (the framework default, Isoline's own dark art) is ours; any other wallpaper,
    // static or live, belongs to the user and is kept. Likewise, when the wallpaper
    // changed and is the default now, the user reset it: auto mode comes back.
    //
    // Every check and every write, including the user's own pick inside Cockpit,
    // runs under [wallpaperMutex]. A wallpaper set by another app at the exact
    // moment of our write can still lose; the next check then notices nothing,
    // because the ids are ours again.

    private val wallpaperMutex = Mutex()

    fun openWallpaperPicker() = repository.openWallpaperPicker()

    /**
     * User deliberately set their own wallpaper from within the launcher: auto mode
     * turns off first, then the picture is applied, so no theme switch can overwrite it.
     */
    suspend fun applyWallpaper(uri: Uri, which: Int): Boolean = wallpaperMutex.withLock {
        val wasAuto = preferences.settings.first().autoThemeWallpaper
        preferences.setAutoThemeWallpaper(false)
        val ok = repository.applyWallpaper(uri, which)
        // Nothing was set, so the current (maybe our) wallpaper keeps following the theme.
        if (!ok && wasAuto) preferences.setAutoThemeWallpaper(true)
        ok
    }

    /** "Auto theme wallpaper" toggle on. [alsoLock] is read from the settings instead. */
    @Suppress("UNUSED_PARAMETER")
    fun enableAutoThemeWallpaper(darkNow: Boolean, alsoLock: Boolean) {
        viewModelScope.launch { syncWallpaper(darkNow, takeOver = true) }
    }

    fun disableAutoThemeWallpaper() {
        viewModelScope.launch {
            wallpaperMutex.withLock { preferences.setAutoThemeWallpaper(false) }
        }
    }

    /** "Also on the lock screen": on applies the current art to the lock screen at once. */
    fun setAutoThemeWallpaperLock(alsoLock: Boolean) {
        viewModelScope.launch {
            // One critical section: a theme sync between the two steps would compare
            // the old lock id with the new flag and wrongly turn auto mode off.
            wallpaperMutex.withLock {
                preferences.setAutoThemeWallpaperLock(alsoLock)
                // The lock wallpaper was not ours until now, so only the home id is checked.
                if (alsoLock &&
                    !syncWallpaperLocked(_isDarkTheme.value, takeOver = false, forceWrite = true, checkLock = false)
                ) {
                    // The lock screen did not get our picture: keep the switch honest.
                    preferences.setAutoThemeWallpaperLock(false)
                }
            }
        }
    }

    /** "Reset to Isoline wallpaper": take the wallpaper back and apply the current art. */
    fun resetToIsolineWallpaper(darkNow: Boolean) {
        viewModelScope.launch { syncWallpaper(darkNow, takeOver = true) }
    }

    /**
     * System light/dark switch or a return to the home screen (from the Activity).
     * The home-screen Image follows [isDarkTheme] at once; the real wallpaper is
     * checked and, if it is still ours, updated in the background.
     */
    fun onThemeChanged(darkNow: Boolean) {
        _isDarkTheme.value = darkNow
        viewModelScope.launch { syncWallpaper(darkNow, takeOver = false) }
    }

    private suspend fun syncWallpaper(darkNow: Boolean, takeOver: Boolean) =
        wallpaperMutex.withLock { syncWallpaperLocked(darkNow, takeOver) }

    /**
     * [syncWallpaper] body; the caller holds [wallpaperMutex] (it is not reentrant).
     *
     * @param takeOver the user asked for the Isoline wallpaper (toggle or reset):
     *   skip the ownership check, turn auto mode on and write.
     * @param forceWrite write even if the recorded theme already matches.
     * @param checkLock also treat a changed lock wallpaper as the user's.
     * @return false only when a write was attempted and failed.
     */
    private suspend fun syncWallpaperLocked(
        darkNow: Boolean,
        takeOver: Boolean,
        forceWrite: Boolean = takeOver,
        checkLock: Boolean = true,
    ): Boolean {
        var settings = preferences.settings.first()
        val current = repository.currentWallpaperIds()
        val theme = if (darkNow) WallpaperTheme.DARK else WallpaperTheme.LIGHT

        if (!takeOver && !settings.wallpaperInitialized) {
            // Not unlocked yet: the wallpaper file cannot be read, decide later.
            if (!repository.isUserUnlocked()) return true
            val legacy = settings.legacyWallpaperFingerprint
            val ours = when {
                // Bookkeeping from before this format: same ids and still marked as
                // managed means we set it (the old code also recorded user wallpapers).
                legacy != null -> legacy == 31 * current.home + current.lock &&
                    settings.legacyWallpaperManaged != false
                else -> runCatching { repository.isDefaultWallpaper() }.getOrDefault(false)
            }
            preferences.setWallpaperState(
                autoTheme = ours && settings.autoThemeWallpaper,
                lastTheme = if (legacy != null) settings.lastAppliedWallpaperTheme else WallpaperTheme.UNKNOWN,
                ids = current,
            )
            settings = preferences.settings.first()
        }

        var write = takeOver
        if (!takeOver) {
            val recorded = settings.recordedWallpaperIds
            val changed = recorded == null || recorded.home != current.home ||
                (checkLock && settings.autoThemeWallpaperLock && recorded.lock != current.lock)
            when {
                changed && repository.isUserUnlocked() &&
                    runCatching { repository.isDefaultWallpaper() }.getOrDefault(false) ->
                    // Someone reset the wallpaper to the default: ours again.
                    write = true
                changed -> {
                    // Someone else set a wallpaper: it is the user's now.
                    preferences.setWallpaperState(
                        autoTheme = false,
                        lastTheme = settings.lastAppliedWallpaperTheme,
                        ids = current,
                    )
                    return true
                }
                !settings.autoThemeWallpaper -> return true
                forceWrite || settings.lastAppliedWallpaperTheme != theme -> write = true
            }
        }
        if (!write) return true

        val which = WallpaperManager.FLAG_SYSTEM or
            (if (settings.autoThemeWallpaperLock) WallpaperManager.FLAG_LOCK else 0)
        val written = repository.applyBundledWallpaper(dark = darkNow, which = which)
            ?: return false
        preferences.setWallpaperState(autoTheme = true, lastTheme = theme, ids = written)
        return true
    }
}
