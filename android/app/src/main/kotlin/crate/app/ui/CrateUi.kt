package crate.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.R
import crate.app.play.NowPlaying
import crate.app.play.coverId
import kotlinx.coroutines.delay

@Composable
fun CrateUi(model: AppModel) {
    val session by model.graph.session.collectAsStateWithLifecycle()
    val now by model.player.now.collectAsStateWithLifecycle()
    Box(Modifier.fillMaxSize().background(Ground)) {
        if (session == null) {
            SignInScreen(model)
            return@Box
        }
        val playerOpen = model.playerOpen && now != null
        // The mini player makes room for the system bar when it is there.
        val room = if (now == null) Modifier.navigationBarsPadding() else Modifier
        Column(Modifier.fillMaxSize().then(room).hiddenIf(playerOpen)) {
            Box(Modifier.weight(1f)) {
                // The library stays underneath, so its scroll position survives a visit to an album.
                Box(Modifier.hiddenIf(model.pages.isNotEmpty())) { LibraryScreen(model) }
                model.pages.lastOrNull()?.let { page ->
                    Box(Modifier.fillMaxSize().background(Ground)) { AlbumScreen(model, page) }
                }
            }
            now?.let { MiniPlayer(model, it) }
        }
        BackHandler(model.pages.isNotEmpty() || model.playerOpen) {
            if (model.playerOpen) model.playerOpen = false else model.pages.removeAt(model.pages.lastIndex)
        }
        AnimatedVisibility(playerOpen, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
            now?.let { PlayerScreen(model, it) }
        }
    }
}

/** Keeps a covered page away from screen readers. */
private fun Modifier.hiddenIf(covered: Boolean) = if (covered) clearAndSetSemantics {} else this

/** The playing position, read again a few times a second while it moves. */
@Composable
fun position(model: AppModel, now: NowPlaying): Long {
    var position by remember(now.songId) { mutableLongStateOf(model.player.positionMs) }
    LaunchedEffect(now.songId, now.isPlaying) {
        while (true) {
            position = model.player.positionMs
            delay(if (now.isPlaying) 250 else 1000)
        }
    }
    return position
}

@Composable
private fun MiniPlayer(model: AppModel, now: NowPlaying) {
    val position = position(model, now)
    Box(
        Modifier.background(Ground).navigationBarsPadding().padding(start = 8.dp, end = 8.dp, bottom = 6.dp)
            .fillMaxWidth().height(62.dp).clip(RoundedCornerShape(14.dp)).background(coverTone(now.metadata.coverId))
            .clickable(onClickLabel = "Open player") { model.playerOpen = true }.testTag("mini-player"),
    ) {
        Row(Modifier.fillMaxSize().padding(start = 9.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            CoverArt(now.metadata.coverId, Modifier.size(44.dp))
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Label(now.metadata.title?.toString().orEmpty(), size = 15.sp, weight = FontWeight.SemiBold)
                Label(now.metadata.artist?.toString().orEmpty(), size = 14.sp, color = Paper.copy(alpha = 0.82f))
            }
            PlayPause(now, model, 24)
            IconButton(R.drawable.ic_next, "Next", model.player::next, icon = 26.dp)
        }
        val fraction = if (now.durationMs > 0) (position.toFloat() / now.durationMs).coerceIn(0f, 1f) else 0f
        Box(Modifier.align(Alignment.BottomStart).padding(horizontal = 10.dp).fillMaxWidth().height(2.dp).background(Paper.copy(alpha = 0.25f))) {
            Box(Modifier.fillMaxWidth(fraction).height(2.dp).background(Paper))
        }
    }
}

@Composable
fun PlayPause(now: NowPlaying, model: AppModel, icon: Int, modifier: Modifier = Modifier) = IconButton(
    if (now.isPlaying || now.isLoading) R.drawable.ic_pause else R.drawable.ic_play,
    if (now.isPlaying || now.isLoading) "Pause" else "Play",
    model.player::toggle, modifier, icon = icon.dp,
)
