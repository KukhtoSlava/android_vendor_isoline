package org.isoline.cockpit.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// The boot animation's colours (vendor/isoline/bootanimation/generate.py).
private val MARK_BACKGROUND = Color(0xFF0D0A0C)
private val MARK_PINK = Color(0xFFFF4F9A)
private val MARK_LIME = Color(0xFFC4F94F)

private const val FLOW_MS = 4_000
private const val SEGMENTS = 72

/**
 * One hill of the mark: rings around ([cx], [cy]) (fractions of the size), [spacing]
 * apart, out to [maxRadius]; [wobble] bends them into contour-like shapes.
 */
private class Hill(
    val cx: Float,
    val cy: Float,
    val spacing: Float,
    val maxRadius: Float,
    val wobble: Float,
    val phase: Float,
)

private val HILLS = listOf(
    Hill(cx = 0.40f, cy = 0.40f, spacing = 0.085f, maxRadius = 0.62f, wobble = 0.10f, phase = 0.3f),
    Hill(cx = 0.70f, cy = 0.68f, spacing = 0.085f, maxRadius = 0.20f, wobble = 0.14f, phase = 1.9f),
)

/**
 * The Isoline mark: contour lines of a small two-peaked terrain, like the boot
 * animation, alternating its pink and lime on its near-black background, and
 * flowing slowly outwards. The background stays dark in both themes, as lime would
 * vanish on a light one. Draws into the whole of [modifier]'s bounds.
 */
@Composable
fun IsolineMark(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "isolineMark")
    // 0..2 ring spacings: after two the alternating colours line up again.
    val flow by transition.animateFloat(
        initialValue = 0f,
        targetValue = 2f,
        animationSpec = infiniteRepeatable(tween(FLOW_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "flow",
    )
    Canvas(modifier = modifier) {
        drawRect(MARK_BACKGROUND)
        clipRect {
            HILLS.forEach { drawHill(it, flow) }
        }
    }
}

private fun DrawScope.drawHill(hill: Hill, flow: Float) {
    val size = size.minDimension
    val stroke = Stroke(width = size * 0.035f, cap = StrokeCap.Round)
    val center = Offset(hill.cx * this.size.width, hill.cy * this.size.height)
    val born = hill.spacing * 0.35f
    // Ring k sits at (k + flow) spacings: rings are born at the summit, move out and
    // fade at maxRadius. k starts at -2 so flow (0..2) never leaves a gap; its parity
    // picks the colour, so a ring keeps its colour all the way out.
    var k = -2
    while (true) {
        val radius = (k + flow) * hill.spacing
        if (radius > hill.maxRadius) break
        if (radius > born) {
            val alpha = minOf(1f, (radius - born) / hill.spacing) *
                minOf(1f, (hill.maxRadius - radius) / hill.spacing)
            drawPath(
                path = contour(center, radius * size, hill),
                color = (if ((k + 2) % 2 == 0) MARK_PINK else MARK_LIME).copy(alpha = alpha),
                style = stroke,
            )
        }
        k++
    }
}

/** A closed, gently bent ring of radius [r] around [center]. */
private fun contour(center: Offset, r: Float, hill: Hill): Path = Path().apply {
    for (i in 0..SEGMENTS) {
        val a = (i % SEGMENTS) * 2f * PI.toFloat() / SEGMENTS
        val bend = 1f + hill.wobble * sin(2f * a + hill.phase) + hill.wobble * 0.5f * cos(3f * a)
        val x = center.x + r * bend * cos(a)
        val y = center.y + r * bend * sin(a)
        if (i == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}
