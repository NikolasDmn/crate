package crate.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.R
import crate.app.play.NowPlaying
import crate.app.play.coverId
import crate.app.play.crateAlbum

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(model: AppModel, now: NowPlaying) {
    val tone = coverTone(now.metadata.coverId)
    val problem by model.player.problem.collectAsStateWithLifecycle()
    val soft = Paper.copy(alpha = 0.82f)
    val player = model.player

    Column(
        Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(tone, tone.shade(0.7f), tone.shade(0.35f))))
            // Taps between the buttons must not reach the page underneath.
            .pointerInput(Unit) {}
            .systemBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(R.drawable.ic_down, "Close player", { model.playerOpen = false }, icon = 26.dp)
            val album = now.metadata.crateAlbum
            Box(
                Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = album != null, onClickLabel = "Go to album") { album?.let(model::open) },
                contentAlignment = Alignment.Center,
            ) { Label(now.metadata.albumTitle?.toString().orEmpty(), size = 15.sp, weight = FontWeight.SemiBold) }
            Spacer(Modifier.size(48.dp))
        }
        Column(Modifier.weight(1f).widthIn(max = 480.dp).padding(horizontal = 26.dp)) {
            Box(Modifier.weight(1f, fill = false).padding(top = 12.dp), contentAlignment = Alignment.Center) {
                CoverArt(now.metadata.coverId, Modifier.shadow(24.dp, RoundedCornerShape(12.dp)), 12.dp)
            }
            Label(now.metadata.title?.toString().orEmpty(), Modifier.padding(top = 24.dp), 26.sp, FontWeight.Bold, lines = 2)
            Label(now.metadata.artist?.toString().orEmpty(), Modifier.padding(top = 3.dp), 17.sp, color = soft)

            var dragged by remember(now.songId) { mutableStateOf<Float?>(null) }
            val position = position(model, now)
            val length = now.durationMs.coerceAtLeast(1).toFloat()
            val shown = dragged ?: position.toFloat().coerceIn(0f, length)
            val colors = SliderDefaults.colors(activeTrackColor = Paper, inactiveTrackColor = Paper.copy(alpha = 0.28f))
            Slider(
                value = shown,
                onValueChange = { dragged = it },
                onValueChangeFinished = {
                    dragged?.let { player.seek(it.toLong()) }
                    dragged = null
                },
                valueRange = 0f..length,
                modifier = Modifier.padding(top = 8.dp).semantics {
                    contentDescription = "Position"
                    stateDescription = "${clock(shown.toLong())} of ${clock(now.durationMs)}"
                },
                thumb = { Box(Modifier.size(16.dp).background(Paper, CircleShape)) },
                track = {
                    SliderDefaults.Track(
                        it, Modifier.height(5.dp), colors = colors, thumbTrackGapSize = 0.dp,
                        drawStopIndicator = null,
                    )
                },
            )
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                Label(clock(shown.toLong()), size = 14.sp, color = soft)
                Label(clock(now.durationMs), size = 14.sp, color = soft)
            }
            if (problem != null) {
                Notice("This song couldn’t be played. Check your connection, then press play.", Modifier.fillMaxWidth().padding(top = 8.dp))
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 14.dp), Arrangement.SpaceBetween, Alignment.CenterVertically,
            ) {
                IconButton(
                    R.drawable.ic_shuffle, if (now.shuffle) "Shuffle, on" else "Shuffle, off", player::shuffle,
                    color = if (now.shuffle) Accent else Paper,
                )
                IconButton(R.drawable.ic_previous, "Previous", player::previous, icon = 32.dp, size = 60.dp)
                val playing = now.isPlaying || now.isLoading
                IconButton(
                    if (playing) R.drawable.ic_pause else R.drawable.ic_play, if (playing) "Pause" else "Play", player::toggle,
                    color = Ground, icon = 34.dp, size = 76.dp, fill = Paper,
                )
                IconButton(R.drawable.ic_next, "Next", player::next, icon = 32.dp, size = 60.dp)
                IconButton(
                    R.drawable.ic_repeat, if (now.repeat) "Repeat, on" else "Repeat, off", player::repeat,
                    color = if (now.repeat) Accent else Paper,
                )
            }
        }
        now.next?.let { next ->
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 10.dp).fillMaxWidth().height(60.dp)
                    .clip(RoundedCornerShape(14.dp)).background(Paper.copy(alpha = 0.08f)).padding(start = 8.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoverArt(next.coverId, Modifier.size(44.dp))
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Label(next.title?.toString().orEmpty(), size = 15.sp, weight = FontWeight.SemiBold)
                    Label("Next, ${next.artist ?: ""}", size = 14.sp, color = soft)
                }
            }
        }
    }
}
