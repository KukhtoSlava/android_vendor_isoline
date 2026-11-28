package org.isoline.cockpit.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "launcher_prefs")

/**
 * Persists the user's launcher choices: hidden apps, the favorites dock, and the
 * appearance settings (grid, icon filter, icon shape). Backed by Preferences DataStore.
 */
class LauncherPreferences(context: Context) {

    private val store = context.applicationContext.dataStore

    /** Package names the user has chosen to hide from the drawer. */
    val hiddenApps: Flow<Set<String>> = store.data.map { it[HIDDEN] ?: emptySet() }

    /** Pinned packages, in the order they were added (dock order). */
    val favoriteApps: Flow<List<String>> = store.data.map { prefs ->
        prefs[FAVORITES]?.split(SEPARATOR)?.filter { it.isNotEmpty() } ?: emptyList()
    }

    /** Recently launched packages, most-recent first (capped at [RECENT_CAP]). */
    val recentApps: Flow<List<String>> = store.data.map { prefs ->
        prefs[RECENT]?.split(SEPARATOR)?.filter { it.isNotEmpty() } ?: emptyList()
    }

    /** All appearance settings as one object. */
    val settings: Flow<LauncherSettings> = store.data.map { p ->
        LauncherSettings(
            layout = p[LAYOUT].toEnum(LayoutMode.GRID),
            columns = (p[COLUMNS] ?: 4).coerceIn(COLUMN_RANGE.first, COLUMN_RANGE.last),
            iconSize = p[ICON_SIZE].toEnum(IconSize.MEDIUM),
            iconFilter = p[ICON_FILTER].toEnum(IconFilter.NONE),
            iconShape = p[ICON_SHAPE].toEnum(IconShape.SYSTEM),
            showStatusWidget = p[SHOW_WIDGET] ?: true,
            autoThemeWallpaper = p[AUTO_THEME_WP] ?: true,
            autoThemeWallpaperLock = p[AUTO_THEME_WP_LOCK] ?: true,
            wallpaperInitialized = p[WP_INITIALIZED] ?: false,
            lastAppliedWallpaperTheme = p[WP_LAST_THEME].toEnum(WallpaperTheme.UNKNOWN),
            recordedWallpaperIds = p[WP_HOME_ID]?.let { home -> WallpaperIds(home, p[WP_LOCK_ID] ?: -1) },
            legacyWallpaperFingerprint = p[WP_LAST_ID],
            legacyWallpaperManaged = p[WP_MANAGED],
        )
    }

    /** Per-widget home placement (position + scale), keyed by [WidgetIds]. */
    val widgetLayout: Flow<Map<String, WidgetPlacement>> =
        store.data.map { parseLayout(it[WIDGET_LAYOUT]) }

    suspend fun setHidden(packageNames: Collection<String>, hidden: Boolean) {
        store.edit { prefs ->
            val current = prefs[HIDDEN] ?: emptySet()
            prefs[HIDDEN] = if (hidden) current + packageNames else current - packageNames.toSet()
        }
    }

    /** Records [packageName] as the most recently launched app. */
    suspend fun pushRecent(packageName: String) {
        store.edit { prefs ->
            val current = prefs[RECENT]?.split(SEPARATOR)?.filter { it.isNotEmpty() } ?: emptyList()
            val updated = (listOf(packageName) + (current - packageName)).take(RECENT_CAP)
            prefs[RECENT] = updated.joinToString(SEPARATOR)
        }
    }

    suspend fun toggleFavorite(packageName: String) {
        store.edit { prefs ->
            val current = prefs[FAVORITES]?.split(SEPARATOR)?.filter { it.isNotEmpty() } ?: emptyList()
            val updated = if (packageName in current) current - packageName else current + packageName
            prefs[FAVORITES] = updated.joinToString(SEPARATOR)
        }
    }

    suspend fun setLayout(mode: LayoutMode) = store.edit { it[LAYOUT] = mode.name }

    suspend fun setColumns(columns: Int) =
        store.edit { it[COLUMNS] = columns.coerceIn(COLUMN_RANGE.first, COLUMN_RANGE.last) }

    suspend fun setIconSize(size: IconSize) = store.edit { it[ICON_SIZE] = size.name }

    suspend fun setIconFilter(filter: IconFilter) = store.edit { it[ICON_FILTER] = filter.name }

    suspend fun setIconShape(shape: IconShape) = store.edit { it[ICON_SHAPE] = shape.name }

    suspend fun setShowStatusWidget(show: Boolean) = store.edit { it[SHOW_WIDGET] = show }

    // --- Auto theme wallpaper ---

    /**
     * Sets only the [LauncherSettings.autoThemeWallpaper] flag; turning it off leaves
     * the current wallpaper as it is. Turning it on goes through [setWallpaperState]
     * once the wallpaper is actually applied.
     */
    suspend fun setAutoThemeWallpaper(enabled: Boolean) =
        store.edit { it[AUTO_THEME_WP] = enabled }

    suspend fun setAutoThemeWallpaperLock(enabled: Boolean) =
        store.edit { it[AUTO_THEME_WP_LOCK] = enabled }

    /**
     * Records, in one atomic write, the wallpaper state right after Cockpit's own
     * change (or after the first ownership decision), and whether auto mode stays on.
     */
    suspend fun setWallpaperState(
        autoTheme: Boolean,
        lastTheme: WallpaperTheme,
        ids: WallpaperIds,
    ) = store.edit {
        it[AUTO_THEME_WP] = autoTheme
        it[WP_INITIALIZED] = true
        it[WP_LAST_THEME] = lastTheme.name
        it[WP_HOME_ID] = ids.home
        it[WP_LOCK_ID] = ids.lock
        it.remove(WP_LAST_ID)
        it.remove(WP_MANAGED)
    }

    suspend fun setWidgetPlacement(id: String, placement: WidgetPlacement) = store.edit {
        val current = parseLayout(it[WIDGET_LAYOUT]).toMutableMap()
        current[id] = placement
        it[WIDGET_LAYOUT] = formatLayout(current)
    }

    suspend fun removeWidgetPlacement(id: String) = store.edit {
        val current = parseLayout(it[WIDGET_LAYOUT]).toMutableMap()
        current.remove(id)
        it[WIDGET_LAYOUT] = formatLayout(current)
    }

    suspend fun resetWidgetLayout() = store.edit { it.remove(WIDGET_LAYOUT) }

    private fun parseLayout(raw: String?): Map<String, WidgetPlacement> =
        raw?.split(";").orEmpty().mapNotNull { entry ->
            runCatching {
                val (id, rest) = entry.split(":", limit = 2)
                val (dx, dy, scale) = rest.split(",")
                id to WidgetPlacement(dx.toFloat(), dy.toFloat(), scale.toFloat())
            }.getOrNull()
        }.toMap()

    private fun formatLayout(map: Map<String, WidgetPlacement>): String =
        map.entries.joinToString(";") { (id, p) -> "$id:${p.dx},${p.dy},${p.scale}" }

    private inline fun <reified T : Enum<T>> String?.toEnum(default: T): T =
        this?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: default

    private companion object {
        val HIDDEN = stringSetPreferencesKey("hidden_apps")
        val FAVORITES = stringPreferencesKey("favorite_apps")
        val RECENT = stringPreferencesKey("recent_apps")
        // Enough to fill the edge panel on a tall screen.
        const val RECENT_CAP = 12
        val LAYOUT = stringPreferencesKey("layout_mode")
        val COLUMNS = intPreferencesKey("grid_columns")
        val ICON_SIZE = stringPreferencesKey("icon_size")
        val ICON_FILTER = stringPreferencesKey("icon_filter")
        val ICON_SHAPE = stringPreferencesKey("icon_shape")
        val SHOW_WIDGET = booleanPreferencesKey("show_status_widget")
        val WIDGET_LAYOUT = stringPreferencesKey("widget_layout")
        val AUTO_THEME_WP = booleanPreferencesKey("auto_theme_wallpaper")
        val AUTO_THEME_WP_LOCK = booleanPreferencesKey("auto_theme_wallpaper_lock")
        val WP_MANAGED = booleanPreferencesKey("wallpaper_managed_by_isoline")
        val WP_LAST_THEME = stringPreferencesKey("wallpaper_last_applied_theme")
        val WP_LAST_ID = intPreferencesKey("wallpaper_last_known_id") // legacy fingerprint
        val WP_INITIALIZED = booleanPreferencesKey("wallpaper_initialized")
        val WP_HOME_ID = intPreferencesKey("wallpaper_home_id")
        val WP_LOCK_ID = intPreferencesKey("wallpaper_lock_id")
        const val SEPARATOR = "\n"
    }
}
