package org.isoline.cockpit

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import org.isoline.cockpit.ui.HomeViewModel
import org.isoline.cockpit.ui.LauncherApp

/**
 * The single Activity that backs the launcher. Because the manifest declares
 * `singleTask` + the HOME intent filter, the system keeps one instance alive and
 * routes the Home button back to it.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: HomeViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Seed the theme flag before the first frame so the wallpaper picks the
        // right art immediately.
        viewModel.onThemeChanged(isNightMode(resources.configuration))
        setContent {
            LauncherApp(viewModel = viewModel)
        }
    }

    override fun onResume() {
        super.onResume()
        // An app may have been installed/uninstalled while we were away.
        viewModel.refresh()
        // Backstop for a theme flip that did not reach us via onConfigurationChanged
        // while backgrounded: re-read the config on resume.
        viewModel.onThemeChanged(isNightMode(resources.configuration))
    }

    /**
     * The manifest declares `configChanges` including `uiMode`, so the system
     * delivers this the instant the light/dark theme flips - even while the
     * launcher is in the background.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        viewModel.onThemeChanged(isNightMode(newConfig))
    }

    private fun isNightMode(config: Configuration): Boolean =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
}
