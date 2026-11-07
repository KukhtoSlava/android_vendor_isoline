package org.isoline.cockpit.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.isoline.cockpit.R
import org.isoline.cockpit.data.AppInfo
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val SWIPE_THRESHOLD = 8f

/**
 * The wallpaper-facing home screen. Deliberately bare: the clock (day of week +
 * date + time) sits about a third of the way down the screen. An empty-area swipe
 * up opens the app drawer, as does a tap on the bottom handle; a long-press on the
 * handle fans out a [RadialAppMenu] of the last few launched apps. Launcher
 * settings are reached from the gear in the drawer.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    recentApps: List<AppInfo>,
    themeWallpaperEnabled: Boolean,
    isDarkTheme: Boolean,
    onOpenDrawer: () -> Unit,
    onLaunchApp: (AppInfo) -> Unit,
    modifier: Modifier = Modifier,
) {
    var radialOpen by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectVerticalDragGestures { _, dragAmount ->
                    if (dragAmount < -SWIPE_THRESHOLD) onOpenDrawer()
                }
            },
    ) {
        // When the auto-theme wallpaper is on, the launcher paints the bundled
        // light/dark art itself instead of relying on WallpaperManager. Flipping
        // the system theme is then just a recomposition - the wallpaper swaps
        // instantly, with none of WallpaperManager.setStream's decode+crop+push
        // latency (that path still runs in the background for the lock screen).
        if (themeWallpaperEnabled) {
            // Decode BOTH once and keep them, so flipping the theme is a pure
            // pointer swap with no decode hitch at all. The choice is driven by
            // [isDarkTheme] (pushed from the Activity) rather than
            // isSystemInDarkTheme(), so a theme flip from the QS shade is reflected
            // the instant the launcher resumes.
            val darkWallpaper = painterResource(R.drawable.isoline_wallpaper_dark)
            val lightWallpaper = painterResource(R.drawable.isoline_wallpaper_light)
            Image(
                painter = if (isDarkTheme) darkWallpaper else lightWallpaper,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Clock parked at ~1/3 of the height: weight 1 above, weight 2 below.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.weight(1f))
            Clock(isDark = isDarkTheme)
            Spacer(Modifier.weight(2f))
        }

        // Bottom app button: tap = open drawer, long-press = radial recents.
        // Round (not oval) and theme-aware so it stays visible on a light wallpaper.
        val onWallpaper = if (isDarkTheme) Color.White else Color(0xFF0F1418)
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 20.dp)
                .size(72.dp)
                .combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onOpenDrawer,
                    onLongClick = { if (recentApps.isNotEmpty()) radialOpen = true },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(onWallpaper.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Apps,
                    contentDescription = null,
                    tint = onWallpaper,
                    modifier = Modifier.size(24.dp),
                )
            }
        }

        if (radialOpen) {
            RadialAppMenu(
                items = recentApps,
                onPick = { app ->
                    radialOpen = false
                    onLaunchApp(app)
                },
                onDismiss = { radialOpen = false },
            )
        }
    }
}

@Composable
private fun Clock(isDark: Boolean, modifier: Modifier = Modifier) {
    val now by produceState(initialValue = Date()) {
        while (true) {
            value = Date()
            delay(1_000L)
        }
    }

    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val dayFormat = remember { SimpleDateFormat("EEEE", Locale.getDefault()) }
    val dateFormat = remember { SimpleDateFormat("d MMMM", Locale.getDefault()) }

    // White on the dark wallpaper, near-black on the light one - otherwise the
    // clock is light-on-light and invisible.
    val textColor = if (isDark) Color.White else Color(0xFF0F1418)

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier,
    ) {
        Text(
            text = timeFormat.format(now),
            color = textColor,
            fontSize = 88.sp,
            fontWeight = FontWeight.Light,
            textAlign = TextAlign.Center,
        )
        Text(
            text = dayFormat.format(now).replaceFirstChar { it.uppercase() },
            color = textColor,
            fontSize = 22.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
        )
        Text(
            text = dateFormat.format(now).replaceFirstChar { it.uppercase() },
            color = textColor,
            fontSize = 16.sp,
            textAlign = TextAlign.Center,
        )
    }
}
