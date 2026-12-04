package com.musicplus.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter

private const val SPIN_MILLIS = 1_000

/**
 * Degrees a loading icon has turned, one turn a second, counter-clockwise (the way the REFRESH arrows point). Call it only while something is loading: it runs for as long as the
 * composable that called it stays in composition, so a call made unconditionally would keep the screen redrawing.
 * The value is read where it is drawn (a `graphicsLayer` block, or [SpinningPainter]), so a turn redraws the icon alone.
 *
 * Driven by the frame clock, not by `rememberInfiniteTransition`: LightOS sets the system animation scales to 0, and Compose's
 * animation APIs honour that, so an infinite transition never moved (seen on the phone). `withFrameNanos` is not scaled.
 */
@Composable
fun rememberSpinDegrees(): State<Float> {
    val degrees = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { now -> degrees.floatValue = -((now - start) / 1_000_000 % SPIN_MILLIS) * 360f / SPIN_MILLIS }
    }
    return degrees
}

/**
 * [inner] drawn in a single [tint] (what `LightIcon` does to its drawable) and turned [degrees] about its centre: a bar button
 * carries a painter, not a modifier, so this is how the loading icon turns there.
 */
class SpinningPainter(
    private val inner: Painter,
    private val tint: Color,
    private val degrees: State<Float>,
    /** Share of the slot the icon fills. The slot keeps its size, so the buttons beside it do not move. */
    private val fill: Float = 1f,
) : Painter() {
    override val intrinsicSize: Size get() = inner.intrinsicSize

    override fun DrawScope.onDraw() {
        val drawn = Size(size.width * fill, size.height * fill)
        rotate(degrees.value) {
            translate((size.width - drawn.width) / 2, (size.height - drawn.height) / 2) {
                with(inner) { draw(drawn, colorFilter = ColorFilter.tint(tint)) }
            }
        }
    }
}
