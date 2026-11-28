package org.isoline.cockpit.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.isoline.cockpit.R
import org.isoline.cockpit.data.AppInfo

private val PANEL_WIDTH = 96.dp
private val EDGE_WIDTH = 20.dp
private val ICON_SIZE = 48.dp
private val ICON_SPACING = 8.dp
private val ALL_APPS_SIZE = 64.dp
private val TRIGGER_DISTANCE = 24.dp
private const val PANEL_HEIGHT_FRACTION = 0.67f
private const val ANIMATION_MS = 500
private const val SCRIM_ALPHA = 0.35f

/**
 * Position of the left edge panel: [progress] goes from 0 (hidden) to 1 (fully
 * out). The panel never stops halfway: a swipe only picks the direction, then
 * [open] or [close] runs the whole [ANIMATION_MS] slide.
 */
@Stable
class EdgePanelState {
    private val animatable = Animatable(0f)

    val progress: Float get() = animatable.value

    /** True while any part of the panel is on screen (recomposes only when it flips). */
    val isShown: Boolean by derivedStateOf { animatable.value > 0f }

    suspend fun open() = slideTo(1f)

    suspend fun close() = slideTo(0f)

    private suspend fun slideTo(target: Float) {
        animatable.animateTo(target, tween(ANIMATION_MS, easing = FastOutSlowInEasing))
    }
}

/**
 * Ubuntu Touch style launcher panel on the left edge of the home screen: the apps
 * last launched from the launcher, newest at the top, as many as fit (it never
 * scrolls), and the "All apps" button at the bottom. It stands on the bottom edge
 * of the screen, two thirds of the screen high. A swipe in from
 * the left edge slides it all the way out; a swipe left on it or beside it, a tap
 * beside it or Back slides it away.
 *
 * The edge strip claims a system gesture exclusion so the swipe reaches us and not
 * the Back gesture. The home activity has no exclusion height limit
 * (DisplayContent.needsGestureExclusionRestrictions), so the whole edge works.
 */
@Composable
fun EdgePanel(
    state: EdgePanelState,
    enabled: Boolean,
    apps: List<AppInfo>,
    onLaunch: (AppInfo) -> Unit,
    onOpenDrawer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    // Remembered: they key the swipe detectors, which must not restart on recomposition.
    val open: () -> Unit = remember(scope, state) { { scope.launch { state.open() } } }
    val close: () -> Unit = remember(scope, state) { { scope.launch { state.close() } } }

    // The panel always lives on the left, also in right-to-left locales.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(modifier = modifier.fillMaxSize()) {
            if (state.isShown) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind { drawRect(Color.Black.copy(alpha = SCRIM_ALPHA * state.progress)) }
                        .pointerInput(Unit) { detectTapGestures { close() } }
                        .horizontalSwipe(towardsRight = false, onSwipe = close),
                )
            }

            if (enabled) {
                Box(
                    modifier = Modifier
                        .width(EDGE_WIDTH)
                        .fillMaxHeight()
                        .systemGestureExclusion()
                        .horizontalSwipe(towardsRight = true, onSwipe = open),
                )
            }

            if (state.isShown) {
                PanelContent(
                    apps = apps,
                    onLaunch = { app ->
                        onLaunch(app)
                        close()
                    },
                    onOpenDrawer = {
                        onOpenDrawer()
                        close()
                    },
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .graphicsLayer { translationX = (state.progress - 1f) * size.width }
                        .width(PANEL_WIDTH)
                        .fillMaxHeight(PANEL_HEIGHT_FRACTION)
                        .horizontalSwipe(towardsRight = false, onSwipe = close),
                )
            }
        }
    }
}

/** Fires [onSwipe] once per gesture, when a drag passes [TRIGGER_DISTANCE] that way. */
private fun Modifier.horizontalSwipe(towardsRight: Boolean, onSwipe: () -> Unit) =
    pointerInput(towardsRight, onSwipe) {
        val trigger = TRIGGER_DISTANCE.toPx()
        var total = 0f
        var fired = false
        detectHorizontalDragGestures(
            onDragStart = {
                total = 0f
                fired = false
            },
        ) { change, dragAmount ->
            total += dragAmount
            val passed = if (towardsRight) total > trigger else total < -trigger
            if (passed && !fired) {
                fired = true
                change.consume()
                onSwipe()
            }
        }
    }

@Composable
private fun PanelContent(
    apps: List<AppInfo>,
    onLaunch: (AppInfo) -> Unit,
    onOpenDrawer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(topEnd = 28.dp))
            .background(colors.surfaceContainer.copy(alpha = 0.94f))
            // Down to the screen's bottom edge, the content above the gesture bar.
            .navigationBarsPadding()
            .padding(top = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // As many icons as fit the space above the button, so the list never scrolls.
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val fit = ((maxHeight + ICON_SPACING) / (ICON_SIZE + ICON_SPACING)).toInt()
            if (apps.isEmpty()) {
                Text(
                    text = stringResource(R.string.edge_panel_no_recents),
                    color = colors.onSurfaceVariant,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(8.dp),
                )
            } else {
                Column(
                    verticalArrangement = Arrangement.spacedBy(ICON_SPACING),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    apps.take(fit).forEach { app ->
                        key(app.packageName) {
                            AppIcon(
                                icon = app.icon,
                                contentDescription = app.label,
                                modifier = Modifier
                                    .size(ICON_SIZE)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { onLaunch(app) },
                            )
                        }
                    }
                }
            }
        }

        // The Ubuntu "BFB" (its logo button opens the app list), here with the
        // Isoline mark and at the bottom where the thumb is.
        val allApps = stringResource(R.string.edge_panel_all_apps)
        IsolineMark(
            modifier = Modifier
                .padding(top = ICON_SPACING, bottom = 12.dp)
                .size(ALL_APPS_SIZE)
                .clip(RoundedCornerShape(20.dp))
                .clickable(onClick = onOpenDrawer)
                .semantics { contentDescription = allApps },
        )
    }
}
