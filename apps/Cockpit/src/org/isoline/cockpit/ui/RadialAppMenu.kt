package org.isoline.cockpit.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import org.isoline.cockpit.data.AppInfo
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A radial fan of app icons that springs up from a point near the bottom-centre
 * of the screen — opened by a long-press on the home-screen handle, used here to
 * surface the last few launched apps.
 *
 * The fan geometry is the positioning approach from gawwr4v/RadialMenu
 * (`RadialMenuMath`): each item sits at `centerAngle + (i - (n-1)/2) * spread`,
 * projected onto a circle of [RADIUS] around the anchor. Deliberately trimmed:
 * no line joining the centre to the items, no centre dot, no drag-select — a
 * plain tap on an icon launches it, a tap anywhere else dismisses.
 */
@Composable
fun RadialAppMenu(
    items: List<AppInfo>,
    onPick: (AppInfo) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return

    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val progress by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = tween(durationMillis = 220),
        label = "radialOpen",
    )

    val density = LocalDensity.current
    val radiusPx = with(density) { RADIUS.toPx() }
    val anchorPx = with(density) { ANCHOR_BOTTOM_MARGIN.toPx() }

    BackHandler { onDismiss() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f * progress))
            .pointerInput(Unit) { detectTapGestures { onDismiss() } },
    ) {
        val count = items.size
        items.forEachIndexed { index, app ->
            // Fan symmetrically around "straight up" (270°); 0° = right, 90° = down.
            val angleDeg = CENTER_ANGLE + (index - (count - 1) / 2f) * SPREAD_DEGREES
            val angleRad = Math.toRadians(angleDeg.toDouble())
            val dx = (cos(angleRad) * radiusPx * progress).roundToInt()
            val dy = (sin(angleRad) * radiusPx * progress).roundToInt()

            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceBright,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset { IntOffset(dx, -anchorPx.roundToInt() + dy) }
                    .alpha(progress)
                    .scale(0.5f + 0.5f * progress)
                    .size(ITEM_SIZE)
                    .pointerInput(app.packageName) {
                        detectTapGestures { onPick(app) }
                    },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    AppIcon(
                        icon = app.icon,
                        contentDescription = app.label,
                        modifier = Modifier.size(ICON_SIZE),
                    )
                }
            }
        }
    }
}

private const val CENTER_ANGLE = 270f
private const val SPREAD_DEGREES = 40f
private val RADIUS = 132.dp
private val ANCHOR_BOTTOM_MARGIN = 108.dp
private val ITEM_SIZE = 58.dp
private val ICON_SIZE = 34.dp
