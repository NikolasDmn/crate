package crate.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.Batch
import crate.app.Page
import crate.app.R
import crate.app.Tab
import crate.app.play.NowPlaying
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
        val room = room()
        Row(Modifier.fillMaxSize().hiddenIf(playerOpen)) {
            if (room != Room.PHONE) SideBar(model, room)
            Column(Modifier.weight(1f).then(if (room == Room.PHONE) Modifier else Modifier.navigationBarsPadding())) {
                // The keyboard covers the bars below first, so a page makes room only for the rest of it.
                var below by remember { mutableIntStateOf(0) }
                val covered = with(LocalDensity.current) { below.toDp() }
                Box(Modifier.weight(1f).consumeWindowInsets(PaddingValues(bottom = covered))) { Pages(model) }
                Column(Modifier.onSizeChanged { below = it.height }) {
                    val small = now?.takeIf { room != Room.WIDE }
                    AnimatedVisibility(small != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                        now?.let { MiniPlayer(model, it) }
                    }
                    AnimatedVisibility(model.selected.isNotEmpty(), enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                        PickedBar(model)
                    }
                    if (room == Room.PHONE) Tabs(model)
                }
            }
            now?.takeIf { room == Room.WIDE }?.let { NowPane(model, it) }
        }
        BackHandler(model.canGoBack) { model.back() }
        BackHandler(model.selected.isNotEmpty()) { model.selected = emptyList() }
        AnimatedVisibility(playerOpen, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
            now?.let { PlayerScreen(model, it) }
        }
        SongSheets(model)
        NoteBar(model, Modifier.align(Alignment.BottomCenter))
    }
}

/** What is picked, and the way out of picking. */
@Composable
private fun PickedBar(model: AppModel) = Row(
    Modifier.fillMaxWidth().background(Raised).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
) {
    IconButton(R.drawable.ic_close, "Stop selecting", { model.selected = emptyList() })
    Label("${model.selected.size} selected", Modifier.weight(1f).padding(start = 4.dp), 16.sp, FontWeight.SemiBold)
    IconButton(R.drawable.ic_more, "What to do with them", {
        val all = model.selected
        if (all.isNotEmpty()) model.batch = Batch(songs(all.size), all, picked = true)
    })
}

@Composable
private fun Pages(model: AppModel) {
    // Keeps scroll positions of pages underneath.
    val holder = rememberSaveableStateHolder()
    AnimatedContent(
        Place(model.tab, model.pages.size, model.pages.lastOrNull()), Modifier.fillMaxSize(),
        transitionSpec = { if (initialState.depth == targetState.depth) swap() else deeper(targetState.depth > initialState.depth) },
        contentKey = { it.key }, label = "pages",
    ) { place -> holder.SaveableStateProvider(place.key) { Shown(model, place) } }
}

/** Where someone is: a tab, and how many pages deep. */
private data class Place(val tab: Tab, val depth: Int, val page: Page?) {
    val key get() = if (page == null) tab.name else "$depth $page"
}

@Composable
private fun Shown(model: AppModel, place: Place) {
    // While one page moves over another, taps meant for the new one must not reach the old one.
    Box(Modifier.fillMaxSize().background(Ground)) {
        when (val page = place.page) {
            null -> when (place.tab) {
                Tab.HOME -> HomeScreen(model)
                Tab.SEARCH -> SearchScreen(model)
                Tab.LIBRARY -> LibraryScreen(model)
            }
            is Page.OfAlbum -> AlbumScreen(model, page.album)
            is Page.OfPlaylist -> PlaylistScreen(model, page.id)
            is Page.OfArtist -> ArtistScreen(model, page.name)
            Page.Figures -> FiguresScreen(model)
            Page.Skipped -> SkippedScreen(model)
            Page.HomeRows -> HomeRowsScreen(model)
            is Page.OfGenre -> GenreScreen(model, page.name)
            is Page.OfDecade -> DecadeScreen(model, page.start)
            is Page.OfWall -> WallScreen(model, page.wall)
            is Page.AddSongs -> AddSongsScreen(model, page.playlistId)
            is Page.OfMix -> MixScreen(model, page.mix)
            is Page.OfSmart -> SmartScreen(model, page.id)
            is Page.Rules -> RulesScreen(model, page.id)
            Page.Downloads -> DownloadsScreen(model)
            Page.History -> HistoryScreen(model)
            Page.Options -> OptionsScreen(model)
            is Page.OfSettings -> SettingsPartScreen(model, page.part)
            Page.Guests -> GuestsScreen(model)
            Page.Gestures -> GesturesScreen(model)
            Page.Deleted -> DeletedScreen(model)
            Page.Sound -> SoundScreen(model)
            Page.Crate -> CrateScreen(model)
            Page.Diary -> DiaryScreen(model)
            Page.Upgrades -> UpgradesScreen(model)
            Page.AddServer -> SignInScreen(model, another = true)
        }
    }
}

internal val tabs = listOf(
    Triple(Tab.HOME, R.drawable.ic_home, "Home"),
    Triple(Tab.SEARCH, R.drawable.ic_search, "Search"),
    Triple(Tab.LIBRARY, R.drawable.ic_library, "Library"),
)

@Composable
private fun Tabs(model: AppModel) = Row(Modifier.fillMaxWidth().background(Ground).navigationBarsPadding()) {
    tabs.forEach { (tab, icon, name) ->
        val on = model.tab == tab
        Column(
            Modifier.weight(1f).height(60.dp).clickable(role = Role.Tab) { model.go(tab) }
                .semantics { selected = on }.testTag("tab-$name"),
            Arrangement.Center, Alignment.CenterHorizontally,
        ) {
            Icon(icon, null, color = if (on) Paper else Muted)
            Label(name, Modifier.padding(top = 3.dp), 12.5.sp, if (on) FontWeight.Bold else FontWeight.Medium, if (on) Paper else Muted)
        }
    }
}

/** Keeps a covered page away from screen readers. */
private fun Modifier.hiddenIf(covered: Boolean) = if (covered) clearAndSetSemantics {} else this

@Composable
private fun NoteBar(model: AppModel, modifier: Modifier) = AnimatedVisibility(
    model.note != null, modifier.navigationBarsPadding().padding(start = 12.dp, end = 12.dp, bottom = 136.dp), enter = fadeIn(), exit = fadeOut(),
) {
    val note = remember { mutableNote() }.also { if (model.note != null) it.value = model.note }.value ?: return@AnimatedVisibility
    Row(
        Modifier.widthIn(max = 520.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Paper).padding(start = 16.dp, end = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label(note.text, Modifier.weight(1f).padding(vertical = 14.dp), 15.sp, FontWeight.Medium, Ground, 2)
        if (note.undo != null) {
            Box(Modifier.height(48.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { model.undo() }.padding(horizontal = 14.dp), Alignment.Center) {
                Label("Undo", size = 15.sp, weight = FontWeight.Bold, color = Ground)
            }
        }
    }
}

// Holds the last message while it fades out.
private fun mutableNote() = androidx.compose.runtime.mutableStateOf<crate.app.Note?>(null)

/** The playing position, read again a few times a second while it moves. */
@Composable
fun position(model: AppModel, now: NowPlaying): MutableLongState {
    val position = remember(now.entry.entry) { mutableLongStateOf(model.player.positionMs) }
    LaunchedEffect(position, now.isPlaying) {
        while (true) {
            position.longValue = model.player.positionMs
            delay(250)
        }
    }
    return position
}

@Composable
fun MiniPlayer(model: AppModel, now: NowPlaying) {
    val position = position(model, now).longValue
    Box(
        Modifier.background(Ground).padding(start = 8.dp, end = 8.dp, bottom = 6.dp)
            .fillMaxWidth().height(62.dp).clip(RoundedCornerShape(14.dp)).background(coverTone(now.song.coverId))
            .clickable(onClickLabel = "Open player") { model.playerOpen = true }.testTag("mini-player"),
    ) {
        Row(Modifier.fillMaxSize().padding(start = 9.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            AnimatedContent(
                now.song, Modifier.weight(1f).skipsSideways(model.player::previous, model.player::next), { swap() },
                contentKey = { it.id }, label = "song",
            ) { song ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CoverArt(song.coverId, Modifier.size(44.dp))
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Label(song.title, size = 15.sp, weight = FontWeight.SemiBold)
                        Label(song.artist, size = 14.sp, color = Paper.copy(alpha = 0.82f))
                    }
                }
            }
            val playing = now.isPlaying || now.isLoading
            IconButton(if (playing) R.drawable.ic_pause else R.drawable.ic_play, if (playing) "Pause" else "Play", model.player::toggle)
            IconButton(R.drawable.ic_next, "Next", model.player::next, icon = 26.dp)
        }
        Bar(
            if (now.durationMs > 0) position.toFloat() / now.durationMs else 0f,
            Modifier.align(Alignment.BottomStart).padding(horizontal = 10.dp), 2,
        )
    }
}

@Composable
fun Bar(fraction: Float, modifier: Modifier = Modifier, height: Int = 4, color: androidx.compose.ui.graphics.Color = Paper) =
    Box(modifier.fillMaxWidth().height(height.dp).clip(RoundedCornerShape(50)).background(Paper.copy(alpha = 0.22f))) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(height.dp).clip(RoundedCornerShape(50)).background(color))
    }
