package crate.app.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import crate.app.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Drag to reorder in a LazyColumn whose rows are all [rowHeight] pixels high.
 * The list on screen changes while the finger moves.
 *
 * Where a row belongs follows from how far the finger went, never from where rows
 * are drawn: those positions are a frame old when a finger moves quickly.
 */
@Stable
class DragState(private val list: LazyListState, private val rowHeight: Float) {
    /** Key of the row being dragged. */
    var dragging by mutableStateOf<Any?>(null)
        private set

    /** Where the finger holds the row, from the top of the list. */
    private var top by mutableFloatStateOf(0f)
    private var start = 0
    private var at = 0
    private var travelled = 0f

    fun start(key: Any) {
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        top = row.offset.toFloat()
        start = row.index
        at = start
        travelled = 0f
        dragging = key
    }

    /** Moves the row by [amount]. Calls [place] with its new index in the list. */
    fun drag(amount: Float, place: (Int) -> Unit) {
        if (dragging == null) return
        top += amount
        travel(amount, place)
    }

    private fun travel(amount: Float, place: (Int) -> Unit) {
        travelled += amount
        val to = (start + (travelled / rowHeight).roundToInt()).coerceIn(0, (list.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
        if (to == at) return
        // The list otherwise scrolls along with the row that was at its top.
        val first = list.firstVisibleItemIndex
        if (first in minOf(at, to)..maxOf(at, to)) list.requestScrollToItem(first, list.firstVisibleItemScrollOffset)
        at = to
        place(to)
    }

    fun stop() {
        dragging = null
    }

    /** How far the row is drawn from its own place. */
    fun shift(key: Any): Float {
        if (dragging != key) return 0f
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return 0f
        return top - row.offset
    }

    /** Scrolls while a row is held near an edge. */
    suspend fun scrollAtEdges(place: (Int) -> Unit) {
        while (dragging != null) {
            val info = list.layoutInfo
            val by = when {
                top < info.viewportStartOffset + rowHeight * 0.3f -> -14f
                top + rowHeight > info.viewportEndOffset - rowHeight * 0.3f -> 14f
                else -> 0f
            }
            if (by != 0f) {
                var scrolled = 0f
                list.scroll { scrolled = scrollBy(by) }
                travel(scrolled, place)
            }
            delay(16)
        }
    }
}

@Composable
fun rememberDragState(list: LazyListState, rowHeight: Dp): DragState {
    val height = with(LocalDensity.current) { rowHeight.toPx() }
    return remember(list, height) { DragState(list, height) }
}

@Composable
fun DragEdges(state: DragState, place: (Int) -> Unit) {
    val latest by rememberUpdatedState(place)
    LaunchedEffect(state.dragging) { if (state.dragging != null) state.scrollAtEdges { latest(it) } }
}

/** The handle at the end of a row. */
@Composable
fun Grip(state: DragState, key: Any, name: String, place: (Int) -> Unit, drop: () -> Unit, nudge: (Int) -> Unit) {
    val onPlace by rememberUpdatedState(place)
    val onDrop by rememberUpdatedState(drop)
    val onNudge by rememberUpdatedState(nudge)
    Box(
        Modifier.size(48.dp)
            .semantics {
                contentDescription = "Move $name"
                customActions = listOf(
                    CustomAccessibilityAction("Move up") { onNudge(-1); true },
                    CustomAccessibilityAction("Move down") { onNudge(1); true },
                )
            }
            .pointerInput(state, key) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    state.start(key)
                    verticalDrag(down.id) { change ->
                        // The change is right even though the row itself moves under the finger.
                        state.drag(change.positionChange().y) { onPlace(it) }
                        change.consume()
                    }
                    state.stop()
                    onDrop()
                }
            },
        Alignment.Center,
    ) { Icon(R.drawable.ic_grip, null, color = Muted) }
}
