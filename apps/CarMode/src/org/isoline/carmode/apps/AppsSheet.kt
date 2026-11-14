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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import org.isoline.carmode.R

/**
 * The all-apps screen of the car screen (step 19, full screen since step 20): over the map
 * and the media card, a title and the apps grid. Opened from the recents carousel's "all
 * apps" tile only; Back and Home close it (no close button, the user's choice).
 * [progress] (0 closed, 1 open) is animated by the car screen: the screen fades in and
 * rises from slightly below. Nothing is composed while it is closed, so touches go through.
 */
@Composable
fun AppsSheet(
    progress: Float,
    apps: List<AppEntry>,
    onLaunch: (AppEntry) -> Unit,
) {
    if (progress <= 0f) return
    val surface = colorResource(R.color.car_surface)
    val onSurface = colorResource(R.color.car_on_surface)
    // Stationary and full screen while the content moves: no touch reaches the car screen
    // below while the screen is up or on its way, not even the strip the rising content
    // has not covered yet.
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
    ) {
        val rise = with(LocalDensity.current) { (maxHeight * RISE).toPx() }
        Column(
            Modifier.fillMaxSize()
                .offset { IntOffset(0, ((1f - progress) * rise).roundToInt()) }
                .alpha(progress)
                .background(surface)
        ) {
            Text(
                stringResource(R.string.apps_all),
                color = onSurface,
                fontSize = 28.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 24.dp, bottom = 8.dp),
            )
            Grid(apps, onSurface, onLaunch)
        }
    }
}

@Composable
private fun Grid(apps: List<AppEntry>, onSurface: Color, onLaunch: (AppEntry) -> Unit) {
    if (apps.isEmpty()) {
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            Text(
                stringResource(R.string.apps_loading),
                color = onSurface.copy(alpha = 0.6f),
                fontSize = 20.sp,
            )
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(CELL),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(apps, key = { "${it.component.flattenToShortString()}/${it.user.hashCode()}" }) {
            app ->
            Column(
                Modifier.clip(RoundedCornerShape(20.dp))
                    .clickable { onLaunch(app) }
                    .padding(vertical = 14.dp, horizontal = 6.dp),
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
                    fontSize = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
        }
    }
}

// Opening: the screen rises by this share of its height while it fades in.
private const val RISE = 0.06f
private val CELL = 128.dp
// AppCatalog renders the icons at this size (ICON_DP).
private val ICON = 72.dp
