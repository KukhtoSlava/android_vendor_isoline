package org.isoline.cockpit.data

/** Number of columns allowed in the app drawer grid. */
val COLUMN_RANGE = 3..6

/** Image-style color filter applied to every app icon. */
enum class IconFilter { NONE, GRAYSCALE, DESATURATED, SEPIA }

/** Icon size buckets for the drawer grid (mapped to dp in the UI layer). */
enum class IconSize { SMALL, MEDIUM, LARGE }

/**
 * Drawer layout. [GRID] is the icon grid; [MINIMAL] is a text-only "Minimal AF"
 * list — app names, no icons, no chrome; [LIST] is a Settings-style vertical list —
 * app icon on the left, label on the right, one row per app.
 */
enum class LayoutMode { GRID, MINIMAL, LIST }

/** Uniform mask applied to app icons. [SYSTEM] keeps the icon's own shape. */
enum class IconShape { SYSTEM, CIRCLE, SQUIRCLE, ROUNDED }

/** Which bundled Isoline wallpaper was last applied by the auto-theme feature. */
enum class WallpaperTheme { UNKNOWN, LIGHT, DARK }

/**
 * WallpaperManager.getWallpaperId for the home and the lock wallpaper. The lock
 * id is -1 while the lock screen shares the home wallpaper. Every change of
 * either wallpaper, including a live wallpaper, gives it a new id.
 */
data class WallpaperIds(val home: Int, val lock: Int)

/**
 * User-configurable launcher settings, persisted via [LauncherPreferences].
 * Kept Compose-free so it lives in the data layer; the UI layer maps the enums
 * to dp / ColorFilter / color schemes. The launcher's color scheme is not
 * configurable — it always tracks the system light/dark setting with Material You.
 */
data class LauncherSettings(
    val layout: LayoutMode = LayoutMode.GRID,
    val columns: Int = 4,
    val iconSize: IconSize = IconSize.MEDIUM,
    val iconFilter: IconFilter = IconFilter.NONE,
    val iconShape: IconShape = IconShape.SYSTEM,
    val showStatusWidget: Boolean = true,

    // --- Auto theme wallpaper ---
    /** Follow the system light/dark theme with the bundled Isoline wallpapers. On by default. */
    val autoThemeWallpaper: Boolean = true,
    /** Whether the auto-theme wallpaper also goes to the lock screen. On by default. */
    val autoThemeWallpaperLock: Boolean = true,
    /**
     * False until Cockpit has decided once who owns the current wallpaper (see
     * HomeViewModel.syncWallpaper). Missing on a new or cleared data store.
     */
    val wallpaperInitialized: Boolean = false,
    /** Theme of the bundled wallpaper Cockpit last applied. */
    val lastAppliedWallpaperTheme: WallpaperTheme = WallpaperTheme.UNKNOWN,
    /** WallpaperManager ids (home, lock) recorded right after Cockpit's own last change. */
    val recordedWallpaperIds: WallpaperIds? = null,
    /** Pre-Isoline bookkeeping (31 * home id + lock id), read once for migration. */
    val legacyWallpaperFingerprint: Int? = null,
    val legacyWallpaperManaged: Boolean? = null,
)
