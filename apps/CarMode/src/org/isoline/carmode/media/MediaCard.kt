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

package org.isoline.carmode.media

import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import org.isoline.carmode.R

/**
 * The media card in the car screen's side panel (step 18, plan section 3): cover, title,
 * source, progress (display only), previous / play-pause / next. Tap on the cover or the
 * title opens the player. Vertical in a tall panel (landscape), horizontal in a wide one
 * (portrait). Empty: "nothing playing" and "continue in <last player>" (with no player used
 * yet: "open <default music app>", step 29). It fills the whole
 * panel, square-cornered, in the car screen's own background color (step 20): one surface
 * with the screen in either theme.
 */
@Composable
fun MediaCard(
    state: MediaState,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onOpen: () -> Unit,
    onContinue: () -> Unit,
) {
    val onSurface = colorResource(R.color.car_on_surface)
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .background(colorResource(R.color.car_background))
            .padding(PADDING)
    ) {
        val tall = maxHeight > maxWidth
        // Wide card: the cover takes at most a third of the width (titles and three buttons
        // need the rest).
        val wideCover = minOf(maxHeight, maxWidth * 0.34f)
        when (state) {
            is MediaState.Empty -> Empty(state, onSurface, onContinue)
            is MediaState.Playing ->
                if (tall) {
                    Column(
                        Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.SpaceEvenly,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        // Shrinks first when the panel is short.
                        Cover(
                            state,
                            Modifier.weight(1f, fill = false).fillMaxWidth()
                                .aspectRatio(1f, matchHeightConstraintsFirst = true),
                            onSurface,
                            onOpen,
                        )
                        Spacer(Modifier.height(12.dp))
                        Titles(state, onSurface, onOpen, Alignment.CenterHorizontally, 26.sp, 18.sp)
                        Spacer(Modifier.height(12.dp))
                        Progress(state, onSurface)
                        Spacer(Modifier.height(8.dp))
                        Controls(state, onSurface, BUTTON_TALL, onPlayPause, onPrevious, onNext)
                    }
                } else {
                    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                        Cover(state, Modifier.size(wideCover), onSurface, onOpen)
                        Spacer(Modifier.width(PADDING))
                        Column(
                            Modifier.weight(1f).fillMaxHeight(),
                            verticalArrangement = Arrangement.SpaceEvenly,
                        ) {
                            Titles(state, onSurface, onOpen, Alignment.Start, 22.sp, 16.sp)
                            Progress(state, onSurface)
                            Controls(state, onSurface, BUTTON_WIDE, onPlayPause, onPrevious, onNext)
                        }
                    }
                }
        }
    }
}

@Composable
private fun Empty(state: MediaState.Empty, onSurface: Color, onContinue: () -> Unit) {
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.media_nothing), color = onSurface, fontSize = 24.sp)
        if (state.lastLabel != null) {
            Spacer(Modifier.height(16.dp))
            Box(
                Modifier.clip(RoundedCornerShape(28.dp))
                    .background(onSurface.copy(alpha = 0.12f))
                    .clickable(onClick = onContinue)
                    .padding(horizontal = 24.dp, vertical = 16.dp)
            ) {
                Text(
                    stringResource(
                        if (state.isFallback) R.string.media_open else R.string.media_continue,
                        state.lastLabel,
                    ),
                    color = onSurface,
                    fontSize = 18.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun Cover(
    state: MediaState.Playing,
    modifier: Modifier,
    onSurface: Color,
    onOpen: () -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    val art = state.art
    if (art != null) {
        Image(
            art.asImageBitmap(),
            contentDescription = state.title,
            contentScale = ContentScale.Crop,
            modifier = modifier.clip(shape).clickable(onClick = onOpen),
        )
    } else {
        Box(
            modifier.clip(shape)
                .background(onSurface.copy(alpha = 0.1f))
                .clickable(onClick = onOpen),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(R.drawable.ic_media_note),
                contentDescription = null,
                tint = onSurface.copy(alpha = 0.5f),
                modifier = Modifier.fillMaxSize(0.4f),
            )
        }
    }
}

@Composable
private fun Titles(
    state: MediaState.Playing,
    onSurface: Color,
    onOpen: () -> Unit,
    align: Alignment.Horizontal,
    titleSize: TextUnit,
    subtitleSize: TextUnit,
) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onOpen), horizontalAlignment = align) {
        Text(
            state.title ?: state.appLabel,
            color = onSurface,
            fontSize = titleSize,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            listOfNotNull(state.subtitle, state.appLabel).distinct().joinToString(" · "),
            color = onSurface.copy(alpha = 0.7f),
            fontSize = subtitleSize,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Display only. Extrapolated once a second while it plays and the car screen is up. */
@Composable
private fun Progress(state: MediaState.Playing, onSurface: Color) {
    if (state.duration <= 0) return
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(state.isPlaying, state.updateTime) {
        now = SystemClock.elapsedRealtime()
        if (!state.isPlaying) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                delay(1000)
            }
        }
    }
    val position =
        if (state.isPlaying) state.position + ((now - state.updateTime) * state.speed).toLong()
        else state.position
    LinearProgressIndicator(
        progress = { (position.toFloat() / state.duration).coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
        color = onSurface,
        trackColor = onSurface.copy(alpha = 0.2f),
    )
}

/**
 * Previous / play-pause / next, centred, the play button 1.25 times the others. They take
 * [size] when there is room and shrink together (never below [BUTTON_MIN]) when the row is
 * narrow: in portrait the column beside the cover is only about 180 dp wide (step 20 fix,
 * the fixed sizes overflowed it).
 */
@Composable
private fun Controls(
    state: MediaState.Playing,
    onSurface: Color,
    size: Dp,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // Width in units of a side button: two side buttons, the play button, two gaps.
        val unit = (maxWidth / (2f + PLAY_SCALE + 2f * GAP_SCALE)).coerceIn(BUTTON_MIN, size)
        Row(
            horizontalArrangement = Arrangement.spacedBy(unit * GAP_SCALE),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(R.drawable.ic_media_previous, R.string.media_previous, onSurface, unit,
                state.canSkipPrevious, onPrevious)
            Button(
                if (state.isPlaying) R.drawable.ic_media_pause else R.drawable.ic_media_play,
                if (state.isPlaying) R.string.media_pause else R.string.media_play,
                onSurface, unit * PLAY_SCALE, true, onPlayPause, filled = true,
            )
            Button(R.drawable.ic_media_next, R.string.media_next, onSurface, unit,
                state.canSkipNext, onNext)
        }
    }
}

@Composable
private fun Button(
    icon: Int,
    label: Int,
    onSurface: Color,
    size: Dp,
    enabled: Boolean,
    onClick: () -> Unit,
    filled: Boolean = false,
) {
    Box(
        Modifier.size(size)
            .clip(CircleShape)
            .background(if (filled) onSurface else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = stringResource(label),
            tint = when {
                filled -> colorResource(R.color.car_background)
                enabled -> onSurface
                else -> onSurface.copy(alpha = 0.3f)
            },
            // The glyphs come out about the same size: the play glyph sits in a filled
            // circle 1.25 times larger, so it takes a smaller share of it.
            modifier = Modifier.size(size * if (filled) 0.46f else 0.6f),
        )
    }
}

// Plan, section 3: buttons of at least 52 dp (vertical card) / 44 dp (horizontal); larger
// for the car since step 20.
private val BUTTON_TALL = 72.dp
private val BUTTON_WIDE = 64.dp
private val BUTTON_MIN = 44.dp
private const val PLAY_SCALE = 1.25f
// The gap between the buttons, in side button widths.
private const val GAP_SCALE = 0.35f
private val PADDING = 24.dp
