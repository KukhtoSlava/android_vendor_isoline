package org.isoline.cockpit.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.isoline.cockpit.ui.theme.SystemBarsAppearanceEffect
import org.isoline.cockpit.ui.theme.CockpitTheme

/**
 * Root composable: applies the system-derived Material You theme, keeps the system
 * bar icons in sync with it, drives the auto-theme wallpaper on a light/dark
 * switch, provides the active icon color filter, then hosts [LauncherRoot].
 */
@Composable
fun LauncherApp(viewModel: HomeViewModel) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()

    CockpitTheme {
        SystemBarsAppearanceEffect()

        // MainActivity handles uiMode itself (no recreate), but this composable
        // recomposes when the config's night flag flips, so keying the effect on
        // it is how a live theme switch reaches the ViewModel.
        val darkTheme = isSystemInDarkTheme()
        LaunchedEffect(darkTheme) { viewModel.onThemeChanged(darkTheme) }

        CompositionLocalProvider(
            LocalIconFilter provides settings.iconFilter,
            LocalIconShape provides settings.iconShape,
        ) {
            LauncherRoot(viewModel = viewModel, settings = settings)
        }
    }
}
