package org.isoline.cockpit.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.isoline.cockpit.R
import org.isoline.cockpit.data.AppInfo
import org.isoline.cockpit.data.LayoutMode

/** Accumulated downward drag (px) on the top handle that dismisses the drawer. */
private const val CLOSE_DRAG_THRESHOLD = 120f

/** Downward over-scroll (dp) past the top of the app list that dismisses the drawer. */
private val PULL_DOWN_DISMISS = 140.dp

/**
 * Full-screen, searchable grid of installed apps. Supports:
 *  - search by label **or** package name (dev-friendly),
 *  - long-press → per-app [AppActionSheet] (info / copy package / activities / uninstall).
 *
 * A drag down from the top handle (or System Back) returns to the home screen.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AppDrawer(
    apps: List<AppInfo>,
    hiddenPackages: Set<String>,
    onLaunch: (AppInfo) -> Unit,
    onOpenAppInfo: (AppInfo) -> Unit,
    onCopyPackage: (AppInfo) -> Unit,
    onInspect: (AppInfo) -> Unit,
    onUninstall: (AppInfo) -> Unit,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit,
    layout: LayoutMode,
    columns: Int,
    iconSize: Dp,
    modifier: Modifier = Modifier,
) {
    var query by remember { mutableStateOf("") }
    var sheetApp by remember { mutableStateOf<AppInfo?>(null) }
    var dragAccum by remember { mutableFloatStateOf(0f) }

    // Pull the app list down past its top (like a normal launcher) to close the
    // drawer. onPostScroll only sees leftover downward delta once the list itself
    // can't scroll up any further, so this never fights normal scrolling.
    val dismissThresholdPx = with(LocalDensity.current) { PULL_DOWN_DISMISS.toPx() }
    val pullDownToDismiss = remember(onClose, dismissThresholdPx) {
        object : NestedScrollConnection {
            var accum = 0f
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // Scrolling the content back up cancels a pending dismiss.
                if (available.y < 0f && accum > 0f) accum = (accum + available.y).coerceAtLeast(0f)
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f) {
                    accum += available.y
                    if (accum >= dismissThresholdPx) {
                        accum = 0f
                        onClose()
                    }
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                accum = 0f
                return Velocity.Zero
            }
        }
    }

    val filtered = remember(apps, query, hiddenPackages) {
        apps.asSequence()
            .filter { it.packageName !in hiddenPackages }
            .filter {
                val q = query.trim()
                q.isBlank() ||
                    it.label.contains(q, ignoreCase = true) ||
                    it.packageName.contains(q, ignoreCase = true)
            }
            .toList()
    }

    // Surface (not a bare .background modifier) so icons/text inherit the correct
    // on-surface content color — otherwise IconButtons render near-invisible on a
    // dark drawer. The LIST layout mirrors the system Settings homepage: a tinted
    // trough (surfaceContainer) behind near-white cards, in both light and dark.
    val drawerColor =
        if (layout == LayoutMode.LIST) MaterialTheme.colorScheme.surfaceContainer
        else MaterialTheme.colorScheme.surface
    Surface(modifier = modifier.fillMaxSize(), color = drawerColor) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(pullDownToDismiss)
                .statusBarsPadding()
                .padding(horizontal = 16.dp),
        ) {
            // Drag-down handle: pull this down (or press Back) to return home.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragEnd = { if (dragAccum > CLOSE_DRAG_THRESHOLD) onClose(); dragAccum = 0f },
                            onDragCancel = { dragAccum = 0f },
                        ) { change, drag ->
                            change.consume()
                            if (drag > 0f) dragAccum += drag
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 36.dp, height = 4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (layout != LayoutMode.MINIMAL) {
                    Text(
                        text = stringResource(R.string.drawer_title),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(
                        Icons.Rounded.Settings,
                        contentDescription = stringResource(R.string.drawer_open_settings),
                    )
                }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                placeholder = { Text(stringResource(R.string.drawer_search_hint)) },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            )

            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(
                            if (apps.isEmpty()) R.string.drawer_loading else R.string.drawer_no_results,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            } else if (layout == LayoutMode.MINIMAL) {
                MinimalAppList(
                    apps = filtered,
                    hiddenPackages = hiddenPackages,
                    onClick = { onLaunch(it) },
                    onLongClick = { sheetApp = it },
                )
            } else if (layout == LayoutMode.LIST) {
                ListAppList(
                    apps = filtered,
                    hiddenPackages = hiddenPackages,
                    onClick = { onLaunch(it) },
                    onLongClick = { sheetApp = it },
                )
            } else {
                LazyVerticalGrid(
                    // Adaptive so the grid reflows with width: `columns` is the
                    // target at a ~360dp portrait width; landscape / larger
                    // widths fit proportionally more, same tile size.
                    columns = GridCells.Adaptive((344.dp / columns).coerceAtLeast(64.dp)),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize().navigationBarsPadding(),
                ) {
                    items(filtered, key = { it.packageName }) { app ->
                        AppGridItem(
                            app = app,
                            hidden = app.packageName in hiddenPackages,
                            iconSize = iconSize,
                            onClick = { onLaunch(app) },
                            onLongClick = { sheetApp = app },
                        )
                    }
                }
            }
        }
    }

    sheetApp?.let { app ->
        AppActionSheet(
            app = app,
            onDismiss = { sheetApp = null },
            onOpenAppInfo = { onOpenAppInfo(app) },
            onCopyPackage = { onCopyPackage(app) },
            onInspect = { onInspect(app) },
            onUninstall = { onUninstall(app) },
        )
    }
}

/** "Minimal AF" layout: a text-only, right-aligned list of app names — no icons. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MinimalAppList(
    apps: List<AppInfo>,
    hiddenPackages: Set<String>,
    onClick: (AppInfo) -> Unit,
    onLongClick: (AppInfo) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().navigationBarsPadding(),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(apps, key = { it.packageName }) { app ->
            Text(
                text = app.label,
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .combinedClickable(onClick = { onClick(app) }, onLongClick = { onLongClick(app) })
                    .padding(horizontal = 12.dp, vertical = 12.dp)
                    .alpha(if (app.packageName in hiddenPackages) 0.45f else 1f),
            )
        }
    }
}

/**
 * Soft pastel fills behind the icon, à la the Settings homepage tiles. Chosen
 * deterministically from the package name so every app keeps a stable color.
 */
private val LIST_ICON_TINTS = listOf(
    Color(0xFFD7E2FF),
    Color(0xFFFFD8E4),
    Color(0xFFFFDCC2),
    Color(0xFFFCE7A6),
    Color(0xFFCDEFD3),
    Color(0xFFE7DDFF),
)

private fun listIconTint(packageName: String): Color =
    LIST_ICON_TINTS[(packageName.hashCode() and Int.MAX_VALUE) % LIST_ICON_TINTS.size]

/**
 * Settings-style layout: one grouped card per app — a pastel circular icon badge
 * on the left, the label on the right — matching the system Settings homepage
 * rows (large outer corners, hairline gaps, near-white card surface).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListAppList(
    apps: List<AppInfo>,
    hiddenPackages: Set<String>,
    onClick: (AppInfo) -> Unit,
    onLongClick: (AppInfo) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().navigationBarsPadding(),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(apps, key = { _, app -> app.packageName }) { index, app ->
            val big = 28.dp
            val small = 4.dp
            val shape = RoundedCornerShape(
                topStart = if (index == 0) big else small,
                topEnd = if (index == 0) big else small,
                bottomStart = if (index == apps.lastIndex) big else small,
                bottomEnd = if (index == apps.lastIndex) big else small,
            )
            AppListRow(
                app = app,
                hidden = app.packageName in hiddenPackages,
                shape = shape,
                onClick = { onClick(app) },
                onLongClick = { onLongClick(app) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AppListRow(
    app: AppInfo,
    hidden: Boolean,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceBright,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (hidden) 0.45f else 1f),
    ) {
        Row(
            modifier = Modifier
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(listIconTint(app.packageName)),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(icon = app.icon, contentDescription = app.label, modifier = Modifier.size(28.dp))
            }
            Spacer(Modifier.size(16.dp))
            Text(
                text = app.label,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AppGridItem(
    app: AppInfo,
    hidden: Boolean,
    iconSize: Dp,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = 8.dp)
            .alpha(if (hidden) 0.45f else 1f),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AppIcon(icon = app.icon, contentDescription = app.label, modifier = Modifier.size(iconSize))
        Text(
            text = app.label,
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}
