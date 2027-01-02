package crate.app.ui

import androidx.compose.material3.TextButton
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.ui.platform.testTag
import crate.app.AppModel
import crate.app.Page
import crate.app.R
import crate.app.SongMenu
import crate.app.play.NowPlaying
import crate.app.play.QueueEntry
import crate.app.play.Sleep
import crate.app.play.SleepTimer
import crate.core.LyricLine
import crate.core.ServerError
import crate.core.Waveform
import crate.core.isVideo
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

@Composable
fun PlayerScreen(model: AppModel, now: NowPlaying) {
    val tone = coverTone(now.song.coverId)
    var sleeping by remember { mutableStateOf(false) }
    val pull = rememberPullDown()
    // Opened again while it was still on its way down.
    LaunchedEffect(model.playerOpen) { if (model.playerOpen) pull.offset.snapTo(0f) }
    // A window flag, apart from what the lyrics page asks of its view, so neither undoes the other.
    val stayOn = model.graph.settings.choices.collectAsStateWithLifecycle().value.screenOn && model.playerOpen
    val window = LocalActivity.current?.window
    DisposableEffect(window, stayOn) {
        if (stayOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    Box(
        Modifier.fillMaxSize().graphicsLayer { translationY = pull.offset.value }
            .background(Brush.verticalGradient(listOf(tone, tone.shade(0.7f), tone.shade(0.35f))))
            // Taps between the buttons must not reach the page underneath.
            .pointerInput(Unit) {},
    ) {
        val face = if (model.soundOpen) Face.SOUND else if (model.queueOpen) Face.QUEUE else if (model.lyricsOpen) Face.LYRICS else Face.SONG
        AnimatedContent(face, Modifier.fillMaxSize(), { overlay(opening = targetState != Face.SONG) }, label = "player") {
            when (it) {
                Face.QUEUE -> QueuePage(model, now, tone)
                Face.LYRICS -> LyricsPage(model, now)
                Face.SOUND -> Box(Modifier.fillMaxSize().background(Ground)) { SoundScreen(model) { model.soundOpen = false } }
                Face.SONG -> NowPage(model, now, pull) { sleeping = true }
            }
        }
        if (sleeping) SleepSheet { sleeping = false }
    }
}

private enum class Face { SONG, QUEUE, LYRICS, SOUND }

@Composable
private fun Top(name: String, close: () -> Unit, title: @Composable (Modifier) -> Unit, end: @Composable () -> Unit) =
    Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(R.drawable.ic_down, name, close, icon = 26.dp)
        title(Modifier.weight(1f))
        end()
    }

/** The cover above the controls, or next to them when the screen is wider than it is high. */
@Composable
private fun BesideOrBelow(modifier: Modifier, wide: Boolean, cover: @Composable (Modifier) -> Unit, controls: @Composable ColumnScope.() -> Unit) {
    if (wide) Row(modifier.padding(horizontal = 26.dp), Arrangement.spacedBy(32.dp), Alignment.CenterVertically) {
        cover(Modifier.weight(1f).fillMaxHeight().padding(bottom = 16.dp))
        Column(Modifier.weight(1f).widthIn(max = 480.dp), content = controls)
    } else Column(modifier.widthIn(max = 480.dp).padding(horizontal = 26.dp), Arrangement.SpaceEvenly) {
        cover(Modifier.weight(1f, fill = false))
        controls()
    }
}

private const val SKIP_MS = 10_000L

private data class Picture(val entry: String, val index: Int, val coverId: String?)

@Composable
private fun NowPage(model: AppModel, now: NowPlaying, pull: PullDown, sleep: () -> Unit) {
    val problem by model.player.problem.collectAsStateWithLifecycle()
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val queue by model.player.queue.collectAsStateWithLifecycle()
    val timer by SleepTimer.sleep.collectAsStateWithLifecycle()
    val player = model.player
    val song = catalog?.song(now.song.id) ?: now.song
    val soft = Paper.copy(alpha = 0.82f)
    // A phone on its side, or a tablet.
    val wide = LocalWindowInfo.current.containerSize.let { it.width > it.height }

    Column(Modifier.fillMaxSize().systemBarsPadding().displayCutoutPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Top("Close player", { model.playerOpen = false }, {
            val album = catalog?.album(song.albumId)
            Box(
                it.height(48.dp).clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = album != null, onClickLabel = "Go to album") { album?.let { a -> model.open(Page.OfAlbum(a)) } },
                Alignment.Center,
            ) { Label(speaker(now) ?: now.entry.from.ifEmpty { song.album }, size = 15.sp, weight = FontWeight.SemiBold) }
        }) {
            CastButton(model, now)
            IconButton(R.drawable.ic_more, "More", { model.menu = SongMenu(song) })
        }
        BesideOrBelow(Modifier.weight(1f), wide, { modifier ->
            val playing = now.isPlaying || now.isLoading
            val scale by animateFloatAsState(if (playing) 1f else 0.9f, spring(0.7f, Spring.StiffnessLow), label = "cover")
            AnimatedContent(
                Picture(now.entry.entry, queue.index, song.coverId),
                modifier.testTag("player-cover").pullsDown(pull) { model.playerOpen = false }
                    .skipsSideways(player::previous, player::next)
                    // Twice on a side of the cover, as in video players. It puts no button on the screen.
                    .pointerInput(Unit) {
                        detectTapGestures(onDoubleTap = { player.skip(if (it.x < size.width / 2) -SKIP_MS else SKIP_MS) })
                    },
                transitionSpec = { deeper(targetState.index >= initialState.index) }, contentAlignment = Alignment.Center,
                contentKey = { it.entry }, label = "cover",
            ) { shown ->
                Box(Modifier.padding(top = 8.dp), Alignment.Center) {
                    CoverArt(
                        shown.coverId,
                        Modifier.graphicsLayer { scaleX = scale; scaleY = scale }.shadow(24.dp, RoundedCornerShape(12.dp)), 12.dp,
                    )
                }
            }
        }) {
            Row(Modifier.padding(top = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label(song.title, size = 25.sp, weight = FontWeight.Bold, lines = 2)
                    Label(
                        song.artist,
                        Modifier.clickable(enabled = !song.isVideo, onClickLabel = "Go to artist") { model.open(Page.OfArtist(song.albumArtist)) }
                            .padding(top = 3.dp),
                        17.sp, color = soft,
                    )
                }
                if (!song.isVideo) IconButton(
                    if (song.favourite) R.drawable.ic_heart_full else R.drawable.ic_heart,
                    if (song.favourite) "Remove from favourites" else "Add to favourites", { model.favourite(song) }, icon = 27.dp,
                )
            }
            Progress(model, now)
            if (problem != null) {
                Notice("Couldn’t play this song", Modifier.fillMaxWidth().padding(top = 8.dp))
            }
            Transport(model, now)
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                IconButton(R.drawable.ic_lyrics, "Lyrics", { model.lyricsOpen = true })
                SoundButton(model, Modifier.weight(1f).padding(horizontal = 8.dp))
                IconButton(
                    R.drawable.ic_moon, if (timer == null) "Sleep timer" else "Sleep timer, on", sleep,
                    fill = if (timer != null) Paper.copy(alpha = 0.2f) else Color.Transparent,
                )
                IconButton(R.drawable.ic_queue, "Queue", { model.queueOpen = true })
            }
        }
        queue.upcoming.firstOrNull()?.takeIf { !wide }?.let { next ->
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 8.dp).fillMaxWidth().height(60.dp).clip(RoundedCornerShape(14.dp))
                    .background(Paper.copy(alpha = 0.08f)).clickable(onClickLabel = "Open queue") { model.queueOpen = true }
                    .padding(start = 8.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoverArt(next.song.coverId, Modifier.size(44.dp))
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Label(next.song.title, size = 15.sp, weight = FontWeight.SemiBold)
                    Label("Next, ${next.song.artist}", size = 14.sp, color = soft)
                }
            }
        }
    }
}

/** Opens what changes the sound, and says what does so now. */
@Composable
private fun SoundButton(model: AppModel, modifier: Modifier) {
    val state = soundState(model)
    Row(
        modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).background(Paper.copy(alpha = if (state.isEmpty()) 0.08f else 0.2f))
            .clickable(role = Role.Button) { model.soundOpen = true }
            .clearAndSetSemantics {
                contentDescription = (listOf("Sound") + state).joinToString(", ")
                role = Role.Button
                onClick { model.soundOpen = true; true }
            }.padding(horizontal = 12.dp),
        Arrangement.Center, Alignment.CenterVertically,
    ) {
        Icon(R.drawable.ic_sound, null, size = 20.dp)
        val more = if (state.size > 1) " +${state.size - 1}" else ""
        Label((state.firstOrNull() ?: "Sound").replace("crossfade", "fade") + more, Modifier.padding(start = 8.dp), 14.5.sp, FontWeight.SemiBold)
    }
}

/** The shape of the playing song, once all of it is on the phone. Works out the next one while it is at it. */
@Composable
private fun waveform(model: AppModel, now: NowPlaying): Waveform? {
    val queue by model.player.queue.collectAsStateWithLifecycle()
    val next = queue.upcoming.firstOrNull()?.song
    val waves = model.graph.waveforms
    val wave by key(now.song.id) {
        produceState<Waveform?>(null) {
            while (value == null) {
                value = waves.of(now.song)
                if (value == null) delay(2_000)
            }
        }
    }
    LaunchedEffect(next?.id, wave != null) {
        while (next != null && wave != null && waves.of(next) == null) delay(10_000)
    }
    return wave
}

/** Where the song is, to drag along. */
@Composable
internal fun Progress(model: AppModel, now: NowPlaying) {
    val soft = Paper.copy(alpha = 0.82f)
    Column {
        var dragged by remember(now.entry.entry) { mutableStateOf<Float?>(null) }
        var position by position(model, now)
        val length = now.durationMs.coerceAtLeast(1).toFloat()
        val shown = dragged ?: position.toFloat().coerceIn(0f, length)
        val wave = waveform(model, now)
        SeekBar(
            fraction = shown / length,
            description = "${clock(shown.toLong())} of ${clock(now.durationMs)}",
            onDrag = { dragged = it * length },
            onSeek = {
                // Shown at once, so the bar doesn't go back for a moment.
                position = (it * length).toLong()
                model.player.seek(position)
                dragged = null
            },
            wave = wave,
        )
        val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
        val left = choices.timeLeft
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
            Label(clock(shown.toLong()), size = 14.sp, color = soft)
            Box(
                Modifier.testTag("song-end")
                    .clickable(onClickLabel = if (left) "Show the length of the song" else "Show the time left") {
                        model.graph.settings.change { it.copy(timeLeft = !left) }
                    }.padding(start = 16.dp, bottom = 6.dp),
            ) {
                val end = if (left) "-" + clock((now.durationMs - shown.toLong()).coerceAtLeast(0)) else clock(now.durationMs)
                Label(end, size = 14.sp, color = soft)
            }
        }
    }
}

@Composable
internal fun Transport(model: AppModel, now: NowPlaying) {
    val player = model.player
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        IconButton(
            R.drawable.ic_shuffle, if (now.shuffle) "Shuffle, on" else "Shuffle, off", model::shuffle,
            fill = if (now.shuffle) Paper.copy(alpha = 0.2f) else Color.Transparent,
        )
        IconButton(R.drawable.ic_previous, "Previous", player::previous, icon = 32.dp, size = 60.dp)
        val playing = now.isPlaying || now.isLoading
        IconButton(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play, if (playing) "Pause" else "Play", player::toggle,
            color = Ground, icon = 34.dp, size = 76.dp, fill = Paper,
        )
        IconButton(R.drawable.ic_next, "Next", player::next, icon = 32.dp, size = 60.dp)
        val repeating = now.repeat != Player.REPEAT_MODE_OFF
        Box(contentAlignment = Alignment.Center) {
            IconButton(
                R.drawable.ic_repeat,
                when (now.repeat) {
                    Player.REPEAT_MODE_ONE -> "Repeat, this song"
                    Player.REPEAT_MODE_ALL -> "Repeat, everything"
                    else -> "Repeat, off"
                },
                player::repeat, fill = if (repeating) Paper.copy(alpha = 0.2f) else Color.Transparent,
            )
            if (now.repeat == Player.REPEAT_MODE_ONE) Label("1", size = 10.sp, weight = FontWeight.ExtraBold)
        }
    }
}

@Composable
private fun QueuePage(model: AppModel, now: NowPlaying, tone: Color) {
    val queue by model.player.queue.collectAsStateWithLifecycle()
    var naming by remember { mutableStateOf(false) }
    // Shown in this order while a row is held; the player is told once it is let go.
    var held by remember { mutableStateOf<List<QueueEntry>?>(null) }
    val upcoming = held ?: queue.upcoming
    val state = rememberLazyListState()
    val drag = rememberDragState(state, 60.dp)
    fun place(key: String, to: Int) {
        val rows = (held ?: queue.upcoming).toMutableList()
        val from = rows.indexOfFirst { it.entry == key }
        if (from < 0 || to !in rows.indices) return
        rows.add(to, rows.removeAt(from))
        held = rows
    }
    DragEdges(drag) { to -> (drag.dragging as? String)?.let { place(it, to) } }
    LaunchedEffect(queue) { held = null }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Top("Close queue", { model.queueOpen = false }, { Label("Queue", it.semantics { heading() }, 20.sp, FontWeight.Bold) }) {
            val extras by model.graph.crate.extras.collectAsStateWithLifecycle()
            if (extras.guests) IconButton(R.drawable.ic_qr, "Let guests add songs", { model.queueOpen = false; model.open(Page.Guests) }, icon = 22.dp)
            if (upcoming.isNotEmpty()) {
                Box(
                    Modifier.padding(end = 8.dp).height(40.dp).clip(RoundedCornerShape(20.dp))
                        .clickable(onClickLabel = "Remove everything after this song") { model.clearQueue() }.padding(horizontal = 12.dp),
                    Alignment.Center,
                ) { Label("Clear", size = 14.5.sp, weight = FontWeight.SemiBold) }
            }
            Box(
                Modifier.padding(end = 8.dp).height(40.dp).clip(RoundedCornerShape(20.dp)).background(Paper.copy(alpha = 0.14f))
                    .clickable { naming = true }.padding(horizontal = 14.dp),
                Alignment.Center,
            ) { Label("Save as playlist", size = 14.5.sp, weight = FontWeight.SemiBold) }
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            CoverArt(now.song.coverId, Modifier.size(64.dp), 8.dp)
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Label(now.song.title, size = 18.sp, weight = FontWeight.SemiBold)
                Label("${now.song.artist}, ${clock(now.durationMs - position(model, now).longValue)} left", size = 14.sp, color = Paper.copy(alpha = 0.82f))
            }
        }
        val earlier by model.player.earlier.collectAsStateWithLifecycle()
        earlier?.takeIf { !now.casting && it.account == model.graph.accountKey }?.let { kept ->
            Row(
                Modifier.fillMaxWidth().clickable { model.player.goBack() }.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(R.drawable.ic_back, null, size = 20.dp)
                Label("Back to ${kept.name.ifEmpty { kept.song.title }}", Modifier.weight(1f).padding(start = 12.dp), 14.5.sp, FontWeight.SemiBold)
            }
        }
        if (upcoming.isEmpty()) Message("Queue is empty")
        else Row(verticalAlignment = Alignment.CenterVertically) {
            Label(
                "${songs(upcoming.size)} left, ${length(upcoming.map { it.song })}" +
                    // When it will all be over, which only means something while it plays through once.
                    if (!now.isPlaying || now.repeat != Player.REPEAT_MODE_OFF) "" else {
                        val left = now.durationMs - position(model, now).longValue + upcoming.sumOf { it.song.durationMs }
                        ", ends ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(System.currentTimeMillis() + left))}"
                    },
                Modifier.weight(1f).padding(start = 16.dp, end = 8.dp, bottom = 6.dp), 14.sp, color = Paper.copy(alpha = 0.82f),
            )
            if (upcoming.size > 1) TextButton({ model.shuffleQueue() }, Modifier.padding(end = 8.dp)) {
                Label("Shuffle", size = 14.5.sp, weight = FontWeight.SemiBold)
            }
        }
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(bottom = 24.dp)) {
            itemsIndexed(upcoming, key = { _, entry -> entry.entry }) { index, entry ->
                val before = upcoming.getOrNull(index - 1)
                Column(Modifier.zIndex(if (drag.dragging == entry.entry) 1f else 0f)) {
                    if (held == null && (before == null || before.added != entry.added || before.byGuest != entry.byGuest)) {
                        Heading(if (entry.byGuest) "Added by guests" else if (entry.added) "Added by you" else "Next from ${entry.from}")
                    }
                    Row(
                        Modifier.fillMaxWidth().graphicsLayer { translationY = drag.shift(entry.entry) }
                            .background(if (drag.dragging == entry.entry) tone.shade(1.25f) else Color.Transparent)
                            .combinedClickable(onClickLabel = "Play", onLongClick = { model.menu = SongMenu(entry.song) }) { model.player.jumpTo(entry) }
                            .height(60.dp).padding(start = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CoverArt(entry.song.coverId, Modifier.size(44.dp))
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Label(entry.song.title, weight = FontWeight.SemiBold)
                            Label(entry.song.artist, size = 14.sp, color = Paper.copy(alpha = 0.75f))
                        }
                        IconButton(R.drawable.ic_close, "Remove ${entry.song.title}", { model.unqueue(entry) }, icon = 18.dp, size = 44.dp)
                        Grip(drag, entry.entry, entry.song.title, { place(entry.entry, it) }, drop = {
                            val to = held?.indexOfFirst { it.entry == entry.entry } ?: -1
                            if (to >= 0 && to != queue.upcoming.indexOfFirst { it.entry == entry.entry }) model.player.move(entry, to) else held = null
                        }) { by -> if (index + by in upcoming.indices) model.player.move(entry, index + by) }
                    }
                }
            }
        }
    }
    if (naming) AskName("Save the queue as a playlist", "", "Save") { name ->
        naming = false
        if (name != null) model.createPlaylist(name, queue.entries.map { it.song })
    }
}

private const val READING_MS = 5_000L
private val LYRIC_SIZES = listOf(18, 22, 28)

@Composable
private fun LyricsPage(model: AppModel, now: NowPlaying) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    var lines by remember(now.song.id) { mutableStateOf<List<LyricLine>?>(null) }
    var problem by remember(now.song.id) { mutableStateOf(false) }
    LaunchedEffect(now.song.id, choices.findLyrics) {
        try {
            lines = model.graph.lyricsOf(now.song.id)
        } catch (e: ServerError) {
            problem = true
        }
    }
    val found = lines
    val position = position(model, now).longValue
    val timed = found.orEmpty().any { it.atMs != null }
    val current = if (timed) found.orEmpty().indexOfLast { (it.atMs ?: Long.MAX_VALUE) <= position + 200 } else -1
    val state = rememberLazyListState()
    // Reading ahead or back is left alone for a few seconds before the page follows the song again.
    var reading by remember(now.song.id) { mutableStateOf(false) }
    val dragged by state.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragged) {
        if (dragged) reading = true
        else if (reading) {
            delay(READING_MS)
            reading = false
        }
    }
    LaunchedEffect(current, reading) { if (current >= 0 && !reading) state.animateScrollToItem((current - 2).coerceAtLeast(0)) }
    // Lines that follow the song are there to be read along, so the screen stays on while they move.
    val view = LocalView.current
    val following = timed && now.isPlaying
    DisposableEffect(view, following) {
        view.keepScreenOn = following
        onDispose { view.keepScreenOn = false }
    }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Top("Close lyrics", { model.lyricsOpen = false }, {
            Column(it) {
                Label(now.song.title, size = 17.sp, weight = FontWeight.Bold)
                Label(now.song.artist, size = 14.sp, color = Paper.copy(alpha = 0.82f))
            }
        }) {
            val playing = now.isPlaying || now.isLoading
            found?.takeIf { it.isNotEmpty() }?.let { lines ->
                Box(
                    Modifier.size(48.dp).clickable(onClickLabel = "Change the text size") {
                        model.graph.settings.change { it.copy(lyricsSize = (it.lyricsSize + 1) % LYRIC_SIZES.size) }
                    }.semantics { contentDescription = "Text size" },
                    Alignment.Center,
                ) { Label("Aa", size = 17.sp, weight = FontWeight.Bold) }
                IconButton(R.drawable.ic_share, "Share lyrics", {
                    model.shareText("${now.song.artist} - ${now.song.title}\n\n" + lines.joinToString("\n") { it.text })
                })
            }
            IconButton(if (playing) R.drawable.ic_pause else R.drawable.ic_play, if (playing) "Pause" else "Play", model.player::toggle)
        }
        when {
            problem -> Message("Lyrics unavailable offline")
            found == null -> Message("Loading")
            found.isEmpty() -> Column {
                Message("No lyrics")
                if (!choices.findLyrics && !now.song.isVideo) {
                    TextButton({ model.graph.settings.change { it.copy(findLyrics = true) } }, Modifier.padding(horizontal = 4.dp)) {
                        Label("Find missing lyrics online", weight = FontWeight.Bold)
                    }
                    Label("Sends song and artist names to lrclib.net", Modifier.padding(horizontal = 16.dp), 14.sp, color = Paper.copy(alpha = 0.82f))
                }
            }
            else -> LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(horizontal = 22.dp, vertical = 16.dp)) {
                itemsIndexed(found) { index, line ->
                    val dim = timed && index != current
                    Label(
                        line.text.ifBlank { " " },
                        Modifier.fillMaxWidth().clickable(enabled = line.atMs != null, onClickLabel = "Play from here") {
                            reading = false
                            line.atMs?.let(model.player::seek)
                        }
                            .padding(vertical = 8.dp),
                        LYRIC_SIZES[choices.lyricsSize.coerceIn(LYRIC_SIZES.indices)].sp, FontWeight.SemiBold, if (dim) Paper.copy(alpha = 0.6f) else Paper, 6,
                    )
                }
            }
        }
    }
}

@Composable
private fun SleepSheet(close: () -> Unit) {
    val timer by SleepTimer.sleep.collectAsStateWithLifecycle()
    Sheet(close) {
        Label("Sleep timer", Modifier.padding(horizontal = 20.dp, vertical = 6.dp), 20.sp, FontWeight.Bold)
        when (val set = timer) {
            is Sleep.At -> {
                val minutes = ((set.time - System.currentTimeMillis()) / 60_000 + 1).coerceAtLeast(1)
                Label("Stops in $minutes min", Modifier.padding(horizontal = 20.dp), 15.sp, color = Muted)
            }
            Sleep.EndOfSong -> Label("Stops when this song ends", Modifier.padding(horizontal = 20.dp), 15.sp, color = Muted)
            Sleep.EndOfAlbum -> Label("Stops when this album ends", Modifier.padding(horizontal = 20.dp), 15.sp, color = Muted)
            null -> Unit
        }
        listOf(15, 30, 45, 60).forEach { minutes ->
            SheetRow(R.drawable.ic_moon, "In $minutes minutes") { SleepTimer.inMinutes(minutes); close() }
        }
        var own by remember { mutableStateOf(false) }
        SheetRow(R.drawable.ic_moon, "Other time") { own = true }
        if (own) AskName("Stop in how many minutes?", "", "Set") { typed ->
            own = false
            typed?.trim()?.toIntOrNull()?.takeIf { it in 1..600 }?.let { SleepTimer.inMinutes(it); close() }
        }
        SheetRow(R.drawable.ic_moon, "At the end of this song") { SleepTimer.atEndOfSong(); close() }
        SheetRow(R.drawable.ic_moon, "At the end of this album") { SleepTimer.atEndOfAlbum(); close() }
        (timer as? Sleep.At)?.let { at ->
            SheetRow(R.drawable.ic_plus, "Add 10 minutes") { SleepTimer.addMinutes(at, 10); close() }
        }
        if (timer != null) SheetRow(R.drawable.ic_close, "Turn off") { SleepTimer.off(); close() }
    }
}
