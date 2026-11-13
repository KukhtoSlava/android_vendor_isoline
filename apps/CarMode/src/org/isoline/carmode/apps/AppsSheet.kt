/*
 * Copyright (C) 2026 The Isoline Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.isoline.carmode.apps

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import org.isoline.carmode.R

/**
 * The all-apps sheet of the car screen (step 19, plan section 3): over the map and the
 * media card, the background dimmed by 20 %. In landscape it comes up from the bottom, in
 * portrait from the right. [progress] (0 closed, 1 open) is driven by the car screen: the
 * swipe on the collapsed map, the tongue, the carousel's tile. Dragging the handle back
 * moves it ([onDrag]: progress delta); [onDragEnd] settles it; a tap on the dimmed
 * background closes it. Nothing is composed while it is closed, so touches go through.
 */
@Composable
fun AppsSheet(
    progress: Float,
    fromBottom: Boolean,
    apps: List<AppEntry>,
    onLaunch: (AppEntry) -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: (velocity: Float) -> Unit,
    onClose: () -> Unit,
) {
    if (progress <= 0f) return
    val surface = colorResource(R.color.car_surface)
    val onSurface = colorResource(R.color.car_on_surface)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val extentPx = with(density) { (if (fromBottom) maxHeight else maxWidth).toPx() }
        // The dimmed background: a tap closes the sheet.
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = DIM * progress))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClose,
                )
        )
        val shift = ((1f - progress) * extentPx).roundToInt()
        val shape =
            if (fromBottom) RoundedCornerShape(topStart = CORNER, topEnd = CORNER)
            else RoundedCornerShape(topStart = CORNER, bottomStart = CORNER)
        val drag = rememberDraggableState { delta ->
            // Towards the closed side is negative progress.
            onDrag(if (fromBottom) -delta / extentPx else -delta / extentPx)
        }
        val handle =
            Modifier.draggable(
                drag,
                if (fromBottom) Orientation.Vertical else Orientation.Horizontal,
                onDragStopped = { velocity -> onDragEnd(-velocity / extentPx) },
            )
        Box(
            (if (fromBottom) {
                Modifier.fillMaxWidth().fillMaxHeight(SHEET_FRACTION)
                    .align(Alignment.BottomCenter)
                    .offset { IntOffset(0, shift) }
            } else {
                Modifier.fillMaxHeight().fillMaxWidth(SHEET_FRACTION)
                    .align(Alignment.CenterEnd)
                    .offset { IntOffset(shift, 0) }
            })
                .clip(shape)
                .background(surface)
                // Taps on the sheet itself do not reach the dimmed background.
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
        ) {
            if (fromBottom) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(32.dp).then(handle), Alignment.Center) {
                        Handle(onSurface, horizontal = true)
                    }
                    Grid(apps, onSurface, onLaunch)
                }
            } else {
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxHeight().width(32.dp).then(handle), Alignment.Center) {
                        Handle(onSurface, horizontal = false)
                    }
                    Grid(apps, onSurface, onLaunch)
                }
            }
        }
    }
}

@Composable
private fun Handle(color: Color, horizontal: Boolean) {
    Box(
        Modifier.size(if (horizontal) 40.dp else 4.dp, if (horizontal) 4.dp else 40.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = 0.4f))
    )
}

@Composable
private fun Grid(apps: List<AppEntry>, onSurface: Color, onLaunch: (AppEntry) -> Unit) {
    if (apps.isEmpty()) {
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            Text(stringResource(R.string.apps_loading), color = onSurface.copy(alpha = 0.6f))
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(CELL),
        modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(apps, key = { "${it.component.flattenToShortString()}/${it.user.hashCode()}" }) {
            app ->
            Column(
                Modifier.clip(RoundedCornerShape(16.dp))
                    .clickable { onLaunch(app) }
                    .padding(vertical = 10.dp, horizontal = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(
                    app.icon.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.size(ICON),
                )
                Text(
                    app.label,
                    color = onSurface,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
        }
    }
}

/**
 * The tongue at the collapsed map's edge: a hint for the swipe. Only drawn: it takes no
 * touches, so a drag starting on it pulls the sheet like anywhere on the map; the car
 * screen turns a tap on its area (at least 48 dp) into opening the sheet.
 */
@Composable
fun Tongue(horizontal: Boolean) {
    val color = colorResource(R.color.car_on_surface)
    // The visible pill is 64x16 dp (plan); the area around it is the touch target.
    Box(
        Modifier.size(if (horizontal) 96.dp else 48.dp, if (horizontal) 48.dp else 96.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(if (horizontal) 64.dp else 16.dp, if (horizontal) 16.dp else 64.dp)
                .clip(CircleShape)
                .background(color.copy(alpha = 0.35f)),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(if (horizontal) 28.dp else 4.dp, if (horizontal) 4.dp else 28.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.9f))
            )
        }
    }
}

// Plan, section 3: the background dimmed by 20 %.
private const val DIM = 0.2f
private const val SHEET_FRACTION = 0.92f
private val CORNER = 28.dp
private val CELL = 96.dp
private val ICON = 56.dp
