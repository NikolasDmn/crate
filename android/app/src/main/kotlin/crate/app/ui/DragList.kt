package crate.app.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import crate.app.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Drag to reorder in a LazyColumn. The list on screen changes while the finger
 * moves; [onDrop] is called once, when it is lifted.
 */
@Stable
class DragState(private val list: LazyListState) {
    /** Key of the row being dragged. */
    var dragging by mutableStateOf<Any?>(null)
        private set

    /** Where the finger holds the row, from the top of the list. */
    private var top by mutableFloatStateOf(0f)

    /** The layout in which the last swap was made. Positions in it are out of date after that. */
    private var swappedIn: LazyListLayoutInfo? = null

    fun start(key: Any) {
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        top = row.offset.toFloat()
        dragging = key
    }

    /** Moves the row by [amount]. Calls [swap] with the key of a row it passes. */
    fun drag(amount: Float, swap: (Any) -> Unit) {
        val key = dragging ?: return
        top += amount
        check(key, swap)
    }

    private fun check(key: Any, swap: (Any) -> Unit) {
        val info = list.layoutInfo
        if (info === swappedIn) return
        val rows = info.visibleItemsInfo
        val me = rows.firstOrNull { it.key == key } ?: return
        val middle = top + me.size / 2f
        val over = rows.firstOrNull { it.key != key && middle > it.offset && middle < it.offset + it.size } ?: return
        // The list otherwise scrolls along with the row that was at its top.
        val first = list.firstVisibleItemIndex
        if (over.index == first || me.index == first) list.requestScrollToItem(first, list.firstVisibleItemScrollOffset)
        swappedIn = info
        swap(over.key)
    }

    /** Lets a quick last move find its place, then lets go of the row. */
    suspend fun settle(swap: (Any) -> Unit) {
        val key = dragging ?: return
        repeat(4) {
            withFrameNanos { }
            if (dragging != key) return
            check(key, swap)
        }
        dragging = null
    }

    /** How far the row is drawn from its own place. */
    fun shift(key: Any): Float {
        if (dragging != key) return 0f
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return 0f
        return top - row.offset
    }

    /** Scrolls while a row is held near an edge. */
    suspend fun scrollAtEdges(swap: (Any) -> Unit) {
        while (true) {
            val key = dragging ?: return
            val info = list.layoutInfo
            val height = info.visibleItemsInfo.firstOrNull { it.key == key }?.size ?: 0
            val edge = height * 1.2f
            val by = when {
                top < info.viewportStartOffset + edge * 0.3f -> -14f
                top + height > info.viewportEndOffset - edge * 0.3f -> 14f
                else -> 0f
            }
            if (by != 0f) {
                list.scroll { scrollBy(by) }
                check(key, swap)
            }
            delay(16)
        }
    }
}

@Composable
fun DragEdges(state: DragState, swap: (Any) -> Unit) {
    val latest by rememberUpdatedState(swap)
    LaunchedEffect(state.dragging) { if (state.dragging != null) state.scrollAtEdges { latest(it) } }
}

/** The handle at the end of a row. */
@Composable
fun Grip(state: DragState, key: Any, name: String, swap: (Any) -> Unit, drop: () -> Unit, nudge: (Int) -> Unit) {
    val scope = rememberCoroutineScope()
    val onSwap by rememberUpdatedState(swap)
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
            .pointerInput(key) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    state.start(key)
                    verticalDrag(down.id) { change ->
                        // The change is right even though the row itself moves under the finger.
                        state.drag(change.positionChange().y) { onSwap(it) }
                        change.consume()
                    }
                    scope.launch {
                        state.settle { onSwap(it) }
                        onDrop()
                    }
                }
            },
        Alignment.Center,
    ) { Icon(R.drawable.ic_grip, null, color = Muted) }
}
