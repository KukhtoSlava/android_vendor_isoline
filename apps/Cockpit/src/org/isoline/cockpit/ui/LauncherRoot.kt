package org.isoline.cockpit.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.isoline.cockpit.R
import org.isoline.cockpit.data.AppInfo
import org.isoline.cockpit.data.LauncherSettings
import kotlinx.coroutines.launch

/**
 * Top-level launcher UI. The home screen (bare centered clock) is always present;
 * the app drawer slides up over it, and the Activity Launcher / Settings open over
 * everything. System Back peels back one layer at a time; the drawer also closes on
 * a swipe down.
 *
 * Uninstalls are confirmed in-app and then run **sequentially** — one system uninstall
 * dialog at a time — since firing several at once makes Android drop all but one.
 */
@Suppress("DEPRECATION") // ACTION_UNINSTALL_PACKAGE returns a result we use to sequence.
@Composable
fun LauncherRoot(viewModel: HomeViewModel, settings: LauncherSettings) {
    val apps by viewModel.apps.collectAsStateWithLifecycle()
    val hidden by viewModel.hiddenPackages.collectAsStateWithLifecycle()
    val recentApps by viewModel.recentApps.collectAsStateWithLifecycle()
    val isDarkTheme by viewModel.isDarkTheme.collectAsStateWithLifecycle()

    var drawerOpen by remember { mutableStateOf(false) }
    var inspecting by remember { mutableStateOf<AppInfo?>(null) }
    var showSettings by remember { mutableStateOf(false) }

    // Uninstall flow: packages awaiting the confirm dialog, then the active queue.
    var pendingUninstall by remember { mutableStateOf<List<String>>(emptyList()) }
    var uninstallQueue by remember { mutableStateOf<List<String>>(emptyList()) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val uninstallLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        // Whatever the user chose, move on to the next queued app and refresh.
        uninstallQueue = uninstallQueue.drop(1)
        viewModel.refresh()
    }

    LaunchedEffect(uninstallQueue) {
        val pkg = uninstallQueue.firstOrNull() ?: return@LaunchedEffect
        val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.fromParts("package", pkg, null))
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)
        val launched = runCatching { uninstallLauncher.launch(intent) }.isSuccess
        if (!launched) uninstallQueue = uninstallQueue.drop(1) // skip and continue
    }

    val copyPackage: (AppInfo) -> Unit = { app ->
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("package", app.packageName))
        Toast.makeText(
            context,
            context.getString(R.string.app_package_copied, app.packageName),
            Toast.LENGTH_SHORT,
        ).show()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        HomeScreen(
            recentApps = recentApps,
            // Paint the bundled themed art while the toggle is on. The user takes
            // over by turning it off (Settings) or by setting their own wallpaper
            // from inside the launcher, which turns it off too.
            themeWallpaperEnabled = settings.autoThemeWallpaper,
            isDarkTheme = isDarkTheme,
            onOpenDrawer = { drawerOpen = true },
            onLaunchApp = { viewModel.launch(it.packageName) },
        )

        AnimatedVisibility(
            visible = drawerOpen,
            enter = slideInVertically(initialOffsetY = { it }),
            exit = slideOutVertically(targetOffsetY = { it }),
        ) {
            AppDrawer(
                apps = apps,
                hiddenPackages = hidden,
                // Launching an app does NOT close the drawer - it stays open so
                // you land back on the app grid when you return.
                onLaunch = { viewModel.launch(it.packageName) },
                onOpenAppInfo = { viewModel.openAppInfo(it.packageName) },
                onCopyPackage = copyPackage,
                onInspect = { inspecting = it },
                onUninstall = { pendingUninstall = listOf(it.packageName) },
                onOpenSettings = { showSettings = true },
                onClose = { drawerOpen = false },
                layout = settings.layout,
                columns = settings.columns,
                iconSize = settings.iconSize.dp,
            )
        }

        AnimatedVisibility(
            visible = inspecting != null,
            enter = fadeIn() + slideInVertically(initialOffsetY = { it / 4 }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 4 }),
        ) {
            inspecting?.let { app ->
                ActivityLauncherScreen(
                    app = app,
                    loadDetails = { viewModel.inspectPackage(it) },
                    onLaunchActivity = { pkg, cls -> viewModel.launchActivity(pkg, cls) },
                    onShareApk = {
                        scope.launch {
                            if (!viewModel.shareApk(app.packageName)) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.inspector_export_apk_failed),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                    onBack = { inspecting = null },
                )
            }
        }

        AnimatedVisibility(
            visible = showSettings,
            enter = fadeIn() + slideInVertically(initialOffsetY = { it / 4 }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 4 }),
        ) {
            SettingsScreen(
                settings = settings,
                onLayout = viewModel::setLayout,
                onColumns = viewModel::setColumns,
                onIconSize = viewModel::setIconSize,
                onIconFilter = viewModel::setIconFilter,
                onIconShape = viewModel::setIconShape,
                onOpenHomeSettings = { viewModel.openHomeSettings() },
                onOpenSystemWallpaper = viewModel::openWallpaperPicker,
                onApplyWallpaper = { uri, which ->
                    scope.launch {
                        val ok = viewModel.applyWallpaper(uri, which)
                        Toast.makeText(
                            context,
                            context.getString(
                                if (ok) R.string.wallpaper_applied else R.string.wallpaper_apply_failed,
                            ),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
                onAutoThemeWallpaper = { enabled, darkNow ->
                    if (enabled) viewModel.enableAutoThemeWallpaper(darkNow, settings.autoThemeWallpaperLock)
                    else viewModel.disableAutoThemeWallpaper()
                },
                onAutoThemeWallpaperLock = viewModel::setAutoThemeWallpaperLock,
                onResetIsolineWallpaper = viewModel::resetToIsolineWallpaper,
                onBack = { showSettings = false },
            )
        }
    }

    if (pendingUninstall.isNotEmpty()) {
        val names = pendingUninstall.mapNotNull { pkg -> apps.firstOrNull { it.packageName == pkg }?.label }
        AlertDialog(
            onDismissRequest = { pendingUninstall = emptyList() },
            title = {
                Text(
                    pluralStringResource(
                        R.plurals.uninstall_confirm_title,
                        pendingUninstall.size,
                        pendingUninstall.size,
                    ),
                )
            },
            text = {
                Text(
                    names.joinToString(", ")
                        .ifBlank { stringResource(R.string.uninstall_confirm_apps_fallback) },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    uninstallQueue = pendingUninstall
                    pendingUninstall = emptyList()
                }) { Text(stringResource(R.string.app_action_uninstall)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingUninstall = emptyList() }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    // Back peels one layer at a time: settings → inspector → drawer → (stay on home).
    BackHandler(enabled = showSettings) { showSettings = false }
    BackHandler(enabled = !showSettings && inspecting != null) { inspecting = null }
    BackHandler(enabled = !showSettings && inspecting == null && drawerOpen) { drawerOpen = false }
}
