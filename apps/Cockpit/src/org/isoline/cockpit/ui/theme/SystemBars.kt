package org.isoline.cockpit.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * Keeps the status-/navigation-bar icon tint in sync with the active light/dark
 * theme.
 *
 * [org.isoline.cockpit.MainActivity] declares `android:configChanges` including
 * `uiMode`, so the Activity is **not** recreated when the user flips the system
 * dark-mode toggle — `enableEdgeToEdge()` runs only once in `onCreate` and the
 * bar-icon appearance it set would otherwise stay frozen at its boot value until
 * the launcher process restarts. This effect re-asserts the appearance on every
 * recomposition (it reads [isSystemInDarkTheme], so a theme change recomposes it),
 * fixing the "status-bar icons keep the old style right after switching" bug.
 */
@Composable
fun SystemBarsAppearanceEffect() {
    val darkTheme = isSystemInDarkTheme()
    val view = LocalView.current
    val window = LocalContext.current.findActivity()?.window

    SideEffect {
        if (window != null && !view.isInEditMode) {
            WindowCompat.getInsetsController(window, view).apply {
                // Light bars => dark icons. Track the theme so the tint flips the
                // instant the scheme does.
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
