package crate.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import crate.core.Waveform

private val rest = Paper.copy(alpha = 0.32f)

/** The song's position. Touch anywhere on it, drag, and let go to jump there. */
@Composable
fun SeekBar(
    fraction: Float,
    description: String,
    onDrag: (Float) -> Unit,
    onSeek: (Float) -> Unit,
    modifier: Modifier = Modifier,
    wave: Waveform? = null,
) {
    // The plain line swells into the shape when it is ready.
    val swell by animateFloatAsState(if (wave == null) 0f else 1f, tween(500), label = "wave")
    val drag by rememberUpdatedState(onDrag)
    val seek by rememberUpdatedState(onSeek)
    val playing by rememberUpdatedState(fraction)
    Spacer(
        modifier.fillMaxWidth().height(48.dp)
            .semantics {
                contentDescription = "Position"
                stateDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                setProgress { seek(it.coerceIn(0f, 1f)); true }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var at = (down.position.x / size.width).coerceIn(0f, 1f)
                    drag(at)
                    horizontalDrag(down.id) { change ->
                        at = (change.position.x / size.width).coerceIn(0f, 1f)
                        drag(at)
                        change.consume()
                    }
                    seek(at)
                }
            }
            .drawWithCache {
                val step = 5.dp.toPx()
                val bars = wave?.fit((size.width / step).toInt().coerceAtLeast(1))
                val middle = size.height / 2
                val thick = 5.dp.toPx()
                onDrawBehind {
                    val x = size.width * playing.coerceIn(0f, 1f)
                    if (bars == null) {
                        drawLine(rest, Offset(0f, middle), Offset(size.width, middle), thick, StrokeCap.Round)
                        drawLine(Paper, Offset(0f, middle), Offset(x, middle), thick, StrokeCap.Round)
                        drawCircle(Paper, 7.5.dp.toPx(), Offset(x, middle))
                        return@onDrawBehind
                    }
                    val lowest = 1.5.dp.toPx()
                    val every = size.width / bars.size
                    fun shape(color: Color) = bars.forEachIndexed { i, bar ->
                        val half = lowest + (middle - lowest - 3.dp.toPx()) * bar * swell
                        val at = every * (i + 0.5f)
                        drawLine(color, Offset(at, middle - half), Offset(at, middle + half), 3.dp.toPx(), StrokeCap.Round)
                    }
                    clipRect(right = x) { shape(Paper) }
                    clipRect(left = x) { shape(rest) }
                }
            },
    )
}
