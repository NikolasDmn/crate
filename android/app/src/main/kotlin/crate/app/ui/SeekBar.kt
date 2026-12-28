package crate.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/** The song's position. Touch anywhere on it, drag, and let go to jump there. */
@Composable
fun SeekBar(
    fraction: Float,
    description: String,
    onDrag: (Float) -> Unit,
    onSeek: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val drag by rememberUpdatedState(onDrag)
    val seek by rememberUpdatedState(onSeek)
    Canvas(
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
            },
    ) {
        val x = size.width * fraction.coerceIn(0f, 1f)
        val thick = 5.dp.toPx()
        drawLine(Paper.copy(alpha = 0.28f), Offset(0f, center.y), Offset(size.width, center.y), thick, StrokeCap.Round)
        drawLine(Paper, Offset(0f, center.y), Offset(x, center.y), thick, StrokeCap.Round)
        drawCircle(Paper, 7.5.dp.toPx(), Offset(x, center.y))
    }
}
