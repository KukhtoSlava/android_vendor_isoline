package org.isoline.cockpit.ui

import android.app.WallpaperManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.isoline.cockpit.R
import org.isoline.cockpit.data.COLUMN_RANGE
import org.isoline.cockpit.data.IconFilter
import org.isoline.cockpit.data.IconShape
import org.isoline.cockpit.data.IconSize
import org.isoline.cockpit.data.LauncherSettings
import org.isoline.cockpit.data.LayoutMode

/**
 * Launcher configuration: grid density, icon color filter, and wallpaper. The
 * launcher always follows the system light/dark setting with Material You colors,
 * so there is no theme choice here. Reached by long-pressing the home screen or
 * the gear in the app drawer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: LauncherSettings,
    onLayout: (LayoutMode) -> Unit,
    onColumns: (Int) -> Unit,
    onIconSize: (IconSize) -> Unit,
    onIconFilter: (IconFilter) -> Unit,
    onIconShape: (IconShape) -> Unit,
    onOpenHomeSettings: () -> Unit,
    onOpenSystemWallpaper: () -> Unit,
    onApplyWallpaper: (Uri, Int) -> Unit,
    onAutoThemeWallpaper: (enabled: Boolean, darkNow: Boolean) -> Unit,
    onAutoThemeWallpaperLock: (Boolean) -> Unit,
    onResetIsolineWallpaper: (darkNow: Boolean) -> Unit,
    onBack: () -> Unit,
) {
    var pendingWallpaper by remember { mutableStateOf<Uri?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) pendingWallpaper = uri
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.settings_title)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.navigate_back),
                            )
                        }
                    },
                )
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Section(stringResource(R.string.settings_layout_header)) {
                    ChipRow(LayoutMode.entries, settings.layout, onLayout) { stringResource(it.labelRes) }
                    val summaryRes = when (settings.layout) {
                        LayoutMode.MINIMAL -> R.string.settings_layout_minimal_summary
                        LayoutMode.LIST -> R.string.settings_layout_list_summary
                        LayoutMode.GRID -> null
                    }
                    if (summaryRes != null) {
                        Text(
                            text = stringResource(summaryRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Section(stringResource(R.string.settings_home_app_header)) {
                    Text(
                        text = stringResource(R.string.settings_home_app_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = onOpenHomeSettings, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.settings_home_app_change))
                    }
                }

                // Grid density and icon styling only apply to the Grid layout.
                if (settings.layout == LayoutMode.GRID) {
                    Section(stringResource(R.string.settings_grid_header)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.settings_grid_columns), Modifier.weight(1f))
                            IconButton(
                                onClick = { onColumns(settings.columns - 1) },
                                enabled = settings.columns > COLUMN_RANGE.first,
                            ) {
                                Icon(
                                    Icons.Rounded.Remove,
                                    contentDescription = stringResource(R.string.settings_grid_columns_decrease),
                                )
                            }
                            Text(settings.columns.toString(), style = MaterialTheme.typography.titleMedium)
                            IconButton(
                                onClick = { onColumns(settings.columns + 1) },
                                enabled = settings.columns < COLUMN_RANGE.last,
                            ) {
                                Icon(
                                    Icons.Rounded.Add,
                                    contentDescription = stringResource(R.string.settings_grid_columns_increase),
                                )
                            }
                        }
                        Text(stringResource(R.string.settings_grid_icon_size), style = MaterialTheme.typography.bodyMedium)
                        ChipRow(IconSize.entries, settings.iconSize, onIconSize) { stringResource(it.labelRes) }
                        Text(stringResource(R.string.settings_grid_icon_shape), style = MaterialTheme.typography.bodyMedium)
                        ChipRow(IconShape.entries, settings.iconShape, onIconShape) { stringResource(it.labelRes) }
                    }

                    Section(stringResource(R.string.settings_icon_filter_header)) {
                        ChipRow(IconFilter.entries, settings.iconFilter, onIconFilter) { stringResource(it.labelRes) }
                    }
                }

                Section(stringResource(R.string.settings_wallpaper_header)) {
                    Button(onClick = onOpenSystemWallpaper, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.settings_wallpaper_system_picker))
                    }
                    OutlinedButton(
                        onClick = {
                            picker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.settings_wallpaper_from_gallery)) }
                }

                Section(stringResource(R.string.settings_theme_wallpaper_header)) {
                    val darkNow = isSystemInDarkTheme()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.settings_auto_theme_wallpaper),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                stringResource(R.string.settings_auto_theme_wallpaper_summary),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.autoThemeWallpaper,
                            onCheckedChange = { onAutoThemeWallpaper(it, darkNow) },
                        )
                    }
                    if (settings.autoThemeWallpaper) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.settings_auto_theme_wallpaper_lock),
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = settings.autoThemeWallpaperLock,
                                onCheckedChange = onAutoThemeWallpaperLock,
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { onResetIsolineWallpaper(darkNow) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.settings_reset_isoline_wallpaper)) }
                }
            }
        }
    }

    pendingWallpaper?.let { uri ->
        WallpaperTargetDialog(
            onDismiss = { pendingWallpaper = null },
            onPick = { which ->
                onApplyWallpaper(uri, which)
                pendingWallpaper = null
            },
        )
    }
}

@Composable
private fun WallpaperTargetDialog(onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.wallpaper_target_title)) },
        text = {
            Column {
                TextButton(onClick = { onPick(WallpaperManager.FLAG_SYSTEM) }) {
                    Text(stringResource(R.string.wallpaper_target_home))
                }
                TextButton(onClick = { onPick(WallpaperManager.FLAG_LOCK) }) {
                    Text(stringResource(R.string.wallpaper_target_lock))
                }
                TextButton(
                    onClick = { onPick(WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK) },
                ) { Text(stringResource(R.string.wallpaper_target_both)) }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        content()
    }
}

@Composable
private fun <T> ChipRow(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: @Composable (T) -> String,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            FilterChip(
                selected = option == selected,
                onClick = { onSelect(option) },
                label = { Text(label(option)) },
            )
        }
    }
}

@get:StringRes
private val LayoutMode.labelRes: Int
    get() = when (this) {
        LayoutMode.GRID -> R.string.layout_mode_grid
        LayoutMode.MINIMAL -> R.string.layout_mode_minimal
        LayoutMode.LIST -> R.string.layout_mode_list
    }

@get:StringRes
private val IconSize.labelRes: Int
    get() = when (this) {
        IconSize.SMALL -> R.string.icon_size_small
        IconSize.MEDIUM -> R.string.icon_size_medium
        IconSize.LARGE -> R.string.icon_size_large
    }

@get:StringRes
private val IconShape.labelRes: Int
    get() = when (this) {
        IconShape.SYSTEM -> R.string.icon_shape_system
        IconShape.CIRCLE -> R.string.icon_shape_circle
        IconShape.SQUIRCLE -> R.string.icon_shape_squircle
        IconShape.ROUNDED -> R.string.icon_shape_rounded
    }

@get:StringRes
private val IconFilter.labelRes: Int
    get() = when (this) {
        IconFilter.NONE -> R.string.icon_filter_none
        IconFilter.GRAYSCALE -> R.string.icon_filter_grayscale
        IconFilter.DESATURATED -> R.string.icon_filter_desaturated
        IconFilter.SEPIA -> R.string.icon_filter_sepia
    }
