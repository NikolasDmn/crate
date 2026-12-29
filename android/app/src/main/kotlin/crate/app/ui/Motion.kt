package crate.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import crate.app.R
import kotlin.math.abs
import kotlinx.coroutines.launch

// All movement answers something the person did or a change of song. Android's "Remove animations" switches it off.

/** One page over another: in from the side when going deeper, back out to it when returning. */
internal fun deeper(forward: Boolean): ContentTransform {
    val way = if (forward) 1 else -1
    return (slideInHorizontally(tween(280, easing = FastOutSlowInEasing)) { way * it / 7 } + fadeIn(tween(220))) togetherWith
        (slideOutHorizontally(tween(280, easing = FastOutSlowInEasing)) { -way * it / 7 } + fadeOut(tween(140)))
}

internal fun swap(): ContentTransform = fadeIn(tween(180)) togetherWith fadeOut(tween(120))

/** The queue or the lyrics, up over the player and down again. */
internal fun overlay(opening: Boolean): ContentTransform =
    if (opening) (slideInVertically(tween(300, easing = FastOutSlowInEasing)) { it / 5 } + fadeIn(tween(220))) togetherWith fadeOut(tween(160))
    else fadeIn(tween(220)) togetherWith (slideOutVertically(tween(260)) { it / 5 } + fadeOut(tween(160)))

/** Gives a little under the finger. */
internal fun Modifier.gives(source: InteractionSource): Modifier = composed {
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.86f else 1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium), label = "press")
    graphicsLayer { scaleX = scale; scaleY = scale }
}

/** An icon that turns into the next one: play into pause, an empty heart into a full one. */
@Composable
internal fun ChangingIcon(@DrawableRes id: Int, color: Color, size: Dp) =
    AnimatedContent(
        id, transitionSpec = {
            (scaleIn(spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium), 0.5f) + fadeIn(tween(120))) togetherWith
                (scaleOut(tween(120), 0.5f) + fadeOut(tween(100)))
        }, contentAlignment = Alignment.Center, label = "icon",
    ) { Icon(it, null, color = color, size = size) }

/** Three small bars over the cover of the playing song. They move while it plays. */
@Composable
internal fun PlayingBars(moving: Boolean) {
    val transition = rememberInfiniteTransition(label = "playing")
    Row(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)).padding(horizontal = 13.dp, vertical = 14.dp),
        Arrangement.SpaceBetween, Alignment.Bottom,
    ) {
        listOf(430, 610, 520).forEachIndexed { i, ms ->
            val height = if (moving) transition.animateFloat(
                0.25f, 1f, infiniteRepeatable(tween(ms), RepeatMode.Reverse), label = "bar $i",
            ) else animateFloatAsState(0.3f, label = "bar $i")
            Row(
                Modifier.width(4.dp).fillMaxHeight()
                    .graphicsLayer { scaleY = height.value; transformOrigin = TransformOrigin(0.5f, 1f) }.background(Paper),
            ) {}
        }
    }
}

/** Follows a finger down, and closes when let go far enough or fast enough. */
@Stable
internal class PullDown {
    val offset = Animatable(0f)
}

@Composable
internal fun rememberPullDown() = remember { PullDown() }

@Composable
internal fun Modifier.pullsDown(pull: PullDown, close: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val far = with(LocalDensity.current) { 140.dp.toPx() }
    val state = rememberDraggableState { by -> scope.launch { pull.offset.snapTo((pull.offset.value + by).coerceAtLeast(0f)) } }
    return draggable(state, Orientation.Vertical, onDragStopped = { speed ->
        if (pull.offset.value > far || (speed > far * 6 && pull.offset.value > far / 4)) close()
        else pull.offset.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
    })
}

/** Swipe the cover to the next song, or back to the one before. */
@Composable
internal fun Modifier.skipsSideways(previous: () -> Unit, next: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val offset = remember { Animatable(0f) }
    val far = with(LocalDensity.current) { 72.dp.toPx() }
    val state = rememberDraggableState { by -> scope.launch { offset.snapTo(offset.value + by) } }
    return draggable(state, Orientation.Horizontal, onDragStopped = { speed ->
        val at = offset.value
        if (abs(at) > far || (abs(speed) > far * 8 && speed * at > 0)) if (at < 0) next() else previous()
        offset.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
    }).graphicsLayer { translationX = offset.value }
}

/** Pull a song to the right to put it on the queue. Its menu offers the same without a swipe. */
@Composable
internal fun Modifier.swipesToQueue(add: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val offset = remember { Animatable(0f) }
    val act by rememberUpdatedState(add)
    val far = with(LocalDensity.current) { 72.dp.toPx() }
    val icon = painterResource(R.drawable.ic_queue)
    val haptics = LocalHapticFeedback.current
    val state = rememberDraggableState { by ->
        scope.launch {
            val next = (offset.value + by).coerceIn(0f, far * 1.5f)
            // Felt once, at the point where letting go adds it.
            if (offset.value < far && next >= far) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            offset.snapTo(next)
        }
    }
    return drawBehind {
        val at = offset.value
        if (at <= 0f) return@drawBehind
        val side = 24.dp.toPx()
        translate(20.dp.toPx(), (size.height - side) / 2) {
            with(icon) {
                draw(Size(side, side), (at / far).coerceAtMost(1f), ColorFilter.tint(if (at >= far) Accent else Muted))
            }
        }
    }.draggable(state, Orientation.Horizontal, onDragStopped = {
        if (offset.value >= far) act()
        offset.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
    }).graphicsLayer { translationX = offset.value }
}
