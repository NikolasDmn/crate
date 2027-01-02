package crate.app.ui

import crate.core.ordered
import crate.core.SongOrder
import crate.core.Similar
import crate.core.Decade
import crate.core.Artist
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import crate.core.Catalog
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.lazy.grid.GridItemSpan
import android.Manifest
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.Wall
import crate.core.AlbumFilter
import crate.core.AlbumOrder
import crate.core.albums
import java.time.Year
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import crate.app.Batch
import crate.app.Page
import crate.app.R
import crate.app.SongMenu
import crate.app.data.PhoneCopy
import crate.app.data.Recent
import crate.app.has
import crate.core.Album
import crate.core.Mix
import crate.core.Playlist
import crate.core.PlaylistVersion
import crate.core.ServerError
import crate.core.Song
import java.text.DateFormat
import java.util.Date

/** The coloured top of an album or playlist. */
@Composable
private fun Header(
    title: String,
    coverId: String?,
    back: () -> Unit,
    lines: @Composable () -> Unit,
    menu: @Composable () -> Unit = {},
    picture: @Composable () -> Unit,
) {
    val tone = coverTone(coverId)
    val large = room() != Room.PHONE
    Column(
        Modifier.fillMaxWidth().background(Brush.verticalGradient(0f to tone, 0.8f to tone.shade(0.5f), 1f to Ground)).statusBarsPadding(),
    ) {
        Row(Modifier.fillMaxWidth().padding(4.dp), Arrangement.SpaceBetween) {
            IconButton(R.drawable.ic_back, "Back", back)
            menu()
        }
        Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), verticalAlignment = Alignment.Bottom) {
            Box(Modifier.size(if (large) 232.dp else 148.dp)) { picture() }
            Column(Modifier.weight(1f).padding(start = if (large) 24.dp else 16.dp)) {
                Label(
                    title, Modifier.semantics { heading() }, (if (title.length > 22) 22.sp else 28.sp) * (if (large) 1.5f else 1f), FontWeight.ExtraBold, lines = 4,
                )
                lines()
            }
        }
    }
}

@Composable
fun Actions(shuffle: () -> Unit, play: () -> Unit, playName: String, first: @Composable () -> Unit) =
    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        first()
        Spacer(Modifier.weight(1f))
        IconButton(R.drawable.ic_shuffle, "Shuffle", shuffle, Modifier.padding(end = 8.dp))
        IconButton(R.drawable.ic_play, playName, play, color = Ground, icon = 28.dp, size = 56.dp, fill = Paper)
    }

private val soft = Paper.copy(alpha = 0.8f)

internal fun length(songs: List<Song>): String {
    val minutes = songs.sumOf { it.durationMs } / 60_000
    return if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"
}

// --- Album ---

@Composable
fun AlbumScreen(model: AppModel, album: Album) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val now by model.player.now.collectAsStateWithLifecycle()
    val saved = remember(catalog, album.id) { catalog?.songsOf(album).orEmpty() }
    var fetched by remember(album.id) { mutableStateOf(emptyList<Song>()) }
    var problem by remember(album.id) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }
    val songs = saved.ifEmpty { fetched }

    // Until the first sync has read every song, an album is fetched when it is opened.
    LaunchedEffect(album.id, saved.isEmpty(), attempt) {
        if (saved.isNotEmpty()) return@LaunchedEffect
        problem = null
        try {
            fetched = model.graph.server?.songs(album).orEmpty()
            if (fetched.isEmpty()) problem = "No songs on this album"
        } catch (e: ServerError) {
            problem = model.explain(e)
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Header(album.name, album.coverId, model::back, lines = {
                Box(Modifier.padding(top = 4.dp).heightIn(min = 40.dp).clickable(onClickLabel = "Go to artist") { model.open(Page.OfArtist(album.artist)) }, Alignment.CenterStart) {
                    Label(album.artist, weight = FontWeight.SemiBold, lines = 2)
                }
                val count = if (songs.isEmpty()) album.songCount else songs.size
                Label(listOfNotNull(album.year?.toString(), songs(count)).joinToString(", "), size = 14.5.sp, color = soft)
                val format = songs.mapNotNull { it.format?.uppercase() }.distinct().singleOrNull()
                if (songs.isNotEmpty()) Label(listOfNotNull(length(songs), format).joinToString(", "), size = 14.5.sp, color = soft)
            }, menu = {
                if (songs.isNotEmpty()) IconButton(R.drawable.ic_more, "More for ${album.name}", { model.batch = Batch(album.name, songs, album.coverId, onPage = true) })
            }) { CoverArt(album.coverId, corner = 10.dp) }
        }
        if (songs.isNotEmpty()) item {
            Actions({ model.playAlbum(album, songs, shuffle = true) }, { model.playAlbum(album, songs) }, "Play album") {
                DownloadButton(model, album.name, songs, copies)
                IconButton(R.drawable.ic_add_to_playlist, "Add album to playlist", { model.adding = songs }, Modifier.padding(start = 4.dp))
                val library by model.catalog.collectAsStateWithLifecycle()
                library?.album(album.id)?.let {
                    IconButton(
                        if (it.favourite) R.drawable.ic_heart_full else R.drawable.ic_heart,
                        if (it.favourite) "Remove album from favourites" else "Add album to favourites",
                        { model.favouriteAlbum(album.id) }, Modifier.padding(start = 4.dp),
                    )
                }
            }
        } else {
            item {
                val text = problem
                if (text == null) Message("Loading") else Column(Modifier.padding(16.dp)) {
                    Notice(text, Modifier.fillMaxWidth())
                    TextButton({ attempt++ }) { Label("Try again", weight = FontWeight.Bold) }
                }
            }
        }
        val discs = songs.map { it.disc }.distinct().size > 1
        val others = catalog?.artists?.firstOrNull { it.name.equals(album.artist, ignoreCase = true) }
            ?.albums.orEmpty().filter { it.id != album.id }
        itemsIndexed(songs, key = { _, song -> song.id }) { index, song ->
            if (discs && (index == 0 || songs[index - 1].disc != song.disc)) {
                Label("Disc ${song.disc}", Modifier.padding(start = 16.dp, top = 16.dp, bottom = 6.dp), 15.sp, FontWeight.Bold)
            }
            TrackLine(model, song, album.artist, now?.song?.id == song.id, copies[song.id]) { model.playAlbum(album, songs, index) }
        }
        if (others.isNotEmpty()) {
            item { Heading("More by ${album.artist}") }
            item { AlbumRow(model, others) }
        }
    }
}

@Composable
private fun TrackLine(model: AppModel, song: Song, albumArtist: String, current: Boolean, copy: PhoneCopy?, play: () -> Unit) = Row(
    Modifier.fillMaxWidth().swipesToQueue({ model.queue(song) }, { model.playNext(song) }).heightIn(min = 56.dp)
        .then(model.selected.let { all -> if (all.isEmpty()) Modifier else Modifier.semantics { selected = all.any { it.id == song.id } } })
        .combinedClickable(
            role = Role.Button, onClickLabel = if (model.selected.isEmpty()) "Play" else "Select",
            onLongClick = { if (model.selected.isEmpty()) model.menu = SongMenu(song) else model.select(song) },
            onClick = { if (model.selected.isEmpty()) play() else model.select(song) },
        )
        .padding(start = 16.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Label(if (song.track > 0) "${song.track}" else "", Modifier.width(32.dp), 15.sp, color = if (current) Accent else Muted)
    Column(Modifier.weight(1f).padding(end = 10.dp)) {
        Label(song.title, weight = FontWeight.SemiBold, color = if (current) Accent else Paper)
        if (song.artist != albumArtist) Label(song.artist, size = 14.sp, color = Muted)
    }
    CopyMark(copy)
    Label(clock(song.durationMs), Modifier.padding(start = 10.dp), 14.sp, color = Muted)
    if (model.selected.isNotEmpty()) PickMark(model.selected.any { it.id == song.id })
    else IconButton(R.drawable.ic_more, "More for ${song.title}", { model.menu = SongMenu(song) }, color = Muted, icon = 22.dp)
}

// --- Playlist ---

@Composable
fun PlaylistScreen(model: AppModel, id: String) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val now by model.player.now.collectAsStateWithLifecycle()
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }

    val all = catalog
    val list = all?.playlists?.firstOrNull { it.id == (model.graph.store.value?.settled(id) ?: id) }
    if (all == null || list == null) {
        Column(Modifier.statusBarsPadding()) {
            TopBar("Playlist", model::back)
            Message("Playlist not found")
        }
        return
    }
    if (editing) {
        EditPlaylist(model, list) { editing = false }
        return
    }
    // Places in the playlist, kept with each song: one the library lacks must not shift the rest.
    val rows = remember(all, list) { list.songIds.mapIndexedNotNull { i, songId -> all.song(songId)?.let { i to it } } }
    // Only a way of looking: the playlist itself keeps its order. Null is that order.
    var sort by rememberSaveable(id) { mutableStateOf<SongOrder?>(null) }
    var sorting by remember { mutableStateOf(false) }
    val sorted = remember(rows, sort) {
        val order = sort ?: return@remember rows
        // The same song can be in a playlist twice, so places are handed out one by one.
        val places = rows.groupByTo(mutableMapOf(), { it.second.id }, { it.first }).mapValues { it.value.toMutableList() }
        rows.map { it.second }.ordered(order).map { places.getValue(it.id).removeAt(0) to it }
    }
    val songs = remember(sorted) { sorted.map { it.second } }
    // As the playlist has them, whatever the page shows: what is shared, saved and pictured.
    val own = remember(rows) { rows.map { it.second } }
    // In a long playlist, a few letters find a song. It still plays on through the whole list.
    var find by rememberSaveable(id) { mutableStateOf("") }
    val words = Catalog.plain(find)
    val shown = remember(sorted, words) {
        sorted.withIndex().filter { words.isEmpty() || words in Catalog.plain("${it.value.second.title} ${it.value.second.artist}") }
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { to ->
        to?.let { model.export(own, it) }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Header(list.name, own.firstNotNullOfOrNull { it.coverId }, model::back, lines = {
                Label("${songs(songs.size)}, ${length(songs)}", Modifier.padding(top = 8.dp), 14.5.sp, color = soft, lines = 2)
                sort?.let { Label("Sorted ${it.label.replaceFirstChar(Char::lowercase)}", size = 14.5.sp, color = soft) }
                val missing = list.songIds.size - songs.size
                if (missing > 0) Label("$missing not in your library", size = 14.5.sp, color = soft)
            }, menu = {
                IconButton(R.drawable.ic_more, "More for ${list.name}", { menu = true })
            }) { Mosaic(own, corner = 10.dp) }
        }
        if (songs.isNotEmpty()) item {
            Actions({ model.playPlaylist(list, songs, shuffle = true) }, { model.playPlaylist(list, songs) }, "Play playlist") {
                DownloadButton(model, list.name, songs, copies, list, list.id in choices.kept)
                val loved = model.isLoved(list, choices.loved)
                IconButton(
                    if (loved) R.drawable.ic_heart_full else R.drawable.ic_heart,
                    if (loved) "Remove from favourite playlists" else "Add to favourite playlists",
                    { model.love(list) }, Modifier.padding(start = 4.dp),
                )
                if (list.editable) IconButton(R.drawable.ic_grip, "Change the order", { editing = true }, Modifier.padding(start = 4.dp))
            }
        } else {
            item { Message("Empty playlist") }
            if (list.editable) item {
                TextButton({ model.open(Page.AddSongs(list.id)) }, Modifier.padding(horizontal = 8.dp)) { Label("Add songs", weight = FontWeight.Bold) }
            }
        }
        if (songs.size > FIND_FROM) item {
            OutlinedTextField(
                find, { find = it },
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).semantics { contentDescription = "Find in playlist" },
                placeholder = { Label("Find in playlist", color = Muted) }, singleLine = true,
                textStyle = TextStyle(fontFamily = Grotesk, fontSize = 17.sp),
            )
        }
        items(shown, key = { "${it.value.first} ${it.value.second.id}" }) { (index, row) ->
            val (place, song) = row
            SongLine(
                model, song, copies[song.id], now?.song?.id == song.id,
                SongMenu(song, list.id.takeIf { list.editable }, place),
            ) { model.playPlaylist(list, songs, index) }
        }
    }

    if (renaming) AskName("Rename playlist", list.name, "Rename") { name ->
        renaming = false
        if (name != null) model.rename(list, name)
    }
    if (history) Versions(model, list) { history = false }
    if (menu) PlaylistSheet(
        model, list, songs, own, { menu = false }, { renaming = true }, { sorting = true }, { history = true }, { export.launch("${list.name}.m3u8") },
    )
    if (sorting) Sheet({ sorting = false }) {
        OrderRow("Playlist order", sort == null) { sort = null; sorting = false }
        SongOrder.entries.forEach { order -> OrderRow(order.label, sort == order) { sort = order; sorting = false } }
    }
}

private const val FIND_FROM = 12

/** [songs] are in the order shown, [own] as the playlist has them. */
@Composable
private fun PlaylistSheet(
    model: AppModel, list: Playlist, songs: List<Song>, own: List<Song>, close: () -> Unit,
    rename: () -> Unit, sort: () -> Unit, versions: () -> Unit, export: () -> Unit,
) = Sheet(close) {
    var more by remember { mutableStateOf(false) }
    if (!more) {
        SheetRow(R.drawable.ic_play_next, "Play next") { close(); model.player.playNext(songs); model.say("Plays next") }
        SheetRow(R.drawable.ic_queue, "Add to queue") { close(); model.player.addToQueue(songs); model.say("Added to the queue") }
        if (list.editable) SheetRow(R.drawable.ic_plus, "Add songs") { close(); model.open(Page.AddSongs(list.id)) }
        if (songs.size > 1) SheetRow(R.drawable.ic_filter, "Sort") { close(); sort() }
        if (list.editable) SheetRow(R.drawable.ic_edit, "Rename") { close(); rename() }
        if (list.editable) SheetRow(R.drawable.ic_close, "Delete playlist") { close(); model.delete(list) }
        SheetRow(R.drawable.ic_more, "More") { more = true }
        return@Sheet
    }
    SheetRow(R.drawable.ic_repeat, "Earlier versions") { close(); versions() }
    if (list.editable && list.songIds.size > list.songIds.toSet().size) {
        SheetRow(R.drawable.ic_check, "Remove duplicates") { close(); model.removeDuplicates(list) }
    }
    SheetRow(R.drawable.ic_add_to_playlist, "Add to another playlist") { close(); model.adding = own }
    SheetRow(R.drawable.ic_library, "Make a copy") { close(); model.copy(list) }
    if (own.isNotEmpty()) SheetRow(R.drawable.ic_home, "Put on home screen") {
        close()
        model.pin(Recent.Kind.PLAYLIST, list.id, list.name, own.firstNotNullOfOrNull { it.coverId })
    }
    SheetRow(R.drawable.ic_share, "Share") { close(); model.sharePlaylist(list.name, own) }
    SheetRow(R.drawable.ic_download, "Export") { close(); export() }
}

@Composable
private fun Versions(model: AppModel, list: Playlist, close: () -> Unit) {
    val versions = remember { model.graph.store.value?.versionsOf(list.id).orEmpty().take(12) }
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    Sheet(close) {
        Label("Earlier versions", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), 20.sp, FontWeight.Bold)
        Label(
            if (versions.isEmpty()) "No earlier versions"
            else "Kept for 30 days",
            Modifier.padding(horizontal = 20.dp), 15.sp, color = Muted, lines = 3,
        )
        versions.forEach { version: PlaylistVersion ->
            SheetRow(R.drawable.ic_repeat, format.format(Date(version.at)), songs(version.songIds.size)) {
                model.restore(list, version.songIds)
                close()
            }
        }
    }
}

private class EditRow(val key: Int, val songId: String)

@Composable
private fun EditPlaylist(model: AppModel, list: Playlist, close: () -> Unit) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val before = remember { list.songIds }
    val rows = remember { mutableStateListOf<EditRow>().apply { before.forEachIndexed { i, id -> add(EditRow(i, id)) } } }
    val state = rememberLazyListState()
    val drag = rememberDragState(state, 62.dp)
    val done = {
        val ids = rows.map { it.songId }
        if (ids != before) model.reorder(list, before, ids)
        close()
    }
    fun place(key: Int, to: Int) {
        val from = rows.indexOfFirst { it.key == key }
        // In one step: a list drawn without the row in between would take it from under the finger.
        if (from >= 0 && to in rows.indices) Snapshot.withMutableSnapshot { rows.add(to, rows.removeAt(from)) }
    }
    androidx.activity.compose.BackHandler { done() }
    DragEdges(drag) { to -> (drag.dragging as? Int)?.let { place(it, to) } }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopBar(list.name, done) { TextButton(done) { Label("Done", weight = FontWeight.Bold) } }
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(bottom = 24.dp)) {
            itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                val song = catalog?.song(row.songId)
                val held = drag.dragging == row.key
                Row(
                    Modifier.fillMaxWidth().zIndex(if (held) 1f else 0f).graphicsLayer { translationY = drag.shift(row.key) }
                        .background(if (held) Raised else Ground).height(62.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val title = song?.title ?: "Not in your library"
                    IconButton(R.drawable.ic_close, "Remove $title", { rows.remove(row) }, color = Muted, icon = 20.dp)
                    CoverArt(song?.coverId, Modifier.size(44.dp))
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Label(title, weight = FontWeight.SemiBold)
                        Label(song?.artist.orEmpty(), size = 14.sp, color = Muted)
                    }
                    Grip(drag, row.key, title, { place(row.key, it) }, {}) { by ->
                        val to = index + by
                        place(row.key, to)
                    }
                }
            }
        }
    }
}

// --- Artist, genre, favourites ---

@Composable
fun ArtistScreen(model: AppModel, name: String) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val artist = remember(catalog, name) { catalog?.artists?.firstOrNull { it.name.equals(name, ignoreCase = true) } }
    val songs = remember(catalog, name) {
        val all = catalog ?: return@remember emptyList()
        artist?.albums?.flatMap { all.songsOf(it) }?.ifEmpty { null } ?: all.songs.filter { it.artist.equals(name, ignoreCase = true) }
    }
    // Settled when the page opens: a song played from the list should not move it under someone's thumb.
    var top by remember(name) { mutableStateOf<List<Song>?>(null) }
    if (top == null && songs.isNotEmpty()) {
        top = songs.filter { it.plays > 0 }.sortedByDescending { it.plays }.take(5)
    }
    // Goes through every song of the library, which is too much to hold the page up for.
    val alike by produceState(emptyList<Artist>(), catalog, name) {
        value = withContext(Dispatchers.Default) { catalog?.let { Similar.artists(it, name) }.orEmpty() }
    }
    // Only an artist with an album here can be given a heart: that is how the server finds them.
    val heart = artist?.takeIf { it.albums.isNotEmpty() }?.let {
        (it.name.lowercase() in catalog?.favouriteArtists.orEmpty()) to { model.favouriteArtist(it.name) }
    }
    AlbumsPage(model, artist?.name ?: name, artist?.albums.orEmpty(), songs, top.orEmpty(), alike, heart) { it.year?.toString().orEmpty() }
}

@Composable
fun GenreScreen(model: AppModel, name: String) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val genre = remember(catalog, name) { catalog?.genres?.firstOrNull { it.name == name } }
    val songs = remember(genre) { genre?.albums?.flatMap { catalog?.songsOf(it).orEmpty() }.orEmpty() }
    AlbumsPage(model, name, genre?.albums.orEmpty(), songs) { it.artist }
}

@Composable
fun DecadeScreen(model: AppModel, start: Int) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val decade = remember(catalog, start) { Decade.of(catalog?.albums.orEmpty()).firstOrNull { it.start == start } }
    val songs = remember(decade) { decade?.albums?.flatMap { catalog?.songsOf(it).orEmpty() }.orEmpty() }
    AlbumsPage(model, "${start}s", decade?.albums.orEmpty(), songs) { "${it.artist}, ${it.year}" }
}

@Composable
fun WallScreen(model: AppModel, wall: Wall) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val albums = remember(catalog, wall) {
        val all = catalog ?: return@remember emptyList()
        when (wall) {
            Wall.ADDED -> all.albums(AlbumOrder.NEWEST).take(WALL_MOST)
            Wall.RELEASED -> {
                val year = Year.now().value
                all.albums(AlbumOrder.YEAR).filter { (it.year ?: 0) in year - 1..year }
            }
            Wall.HEARTED -> all.albums(AlbumOrder.NAME).filter { it.favourite }
            Wall.UNPLAYED -> all.albums(AlbumOrder.NAME).filter { AlbumFilter.Unplayed.keeps(it, all) }
        }
    }
    val songs = remember(albums) { albums.flatMap { catalog?.songsOf(it).orEmpty() } }
    AlbumsPage(model, wall.title, albums, songs) { it.artist }
}

private const val WALL_MOST = 100

/** Songs that shuffle passes over. Each one's menu puts it back. */
@Composable
fun SkippedScreen(model: AppModel) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val songs = remember(catalog, choices.skipped) { catalog?.songs?.filter { it.id in choices.skipped }.orEmpty() }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopBar("Left out of shuffle", model::back)
        if (songs.isEmpty()) Message("No songs") else {
            if (songs.size > 1) TextButton({ model.graph.settings.change { it.copy(skipped = emptySet()) } }, Modifier.padding(horizontal = 4.dp)) {
                Label("Include all in shuffle", weight = FontWeight.SemiBold, color = Muted)
            }
            SongsOf(model, songs, "Left out of shuffle")
        }
    }
}

@Composable
private fun AlbumsPage(
    model: AppModel, title: String, albums: List<Album>, songs: List<Song>, top: List<Song> = emptyList(), alike: List<Artist> = emptyList(),
    heart: Pair<Boolean, () -> Unit>? = null, about: (Album) -> String,
) {
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val now by model.player.now.collectAsStateWithLifecycle()
    val head = @Composable {
        // How much there is, before deciding to play all of it.
        val count = if (albums.size == 1) "1 album" else "${albums.size} albums"
        val lines = listOf(listOfNotNull(count.takeIf { albums.isNotEmpty() }, songs(songs.size).takeIf { songs.isNotEmpty() }).joinToString(", "))
        SongsHeader(
            model, title, albums.firstNotNullOfOrNull { it.coverId } ?: songs.firstNotNullOfOrNull { it.coverId },
            lines + if (songs.isEmpty()) emptyList() else listOf(length(songs)), songs, { model.player.shuffled(songs, title) }, { model.player.play(songs, 0, title) }, "Play all",
            round = heart != null,
        ) {
            heart?.let { (on, toggle) ->
                IconButton(
                    if (on) R.drawable.ic_heart_full else R.drawable.ic_heart,
                    if (on) "Remove artist from favourites" else "Add artist to favourites", toggle,
                )
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (albums.isEmpty() && songs.isNotEmpty()) {
            SongsOf(model, songs, title, head)
            return@Column
        }
        LazyVerticalGrid(
            GridCells.Adaptive(140.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) { Box(Modifier.bleeds()) { head() } }
            if (top.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                // The rows bring their own margins.
                Column(Modifier.bleeds()) {
                    Heading("Played most")
                    top.forEachIndexed { index, song ->
                        SongLine(model, song, copies[song.id], now?.song?.id == song.id) { model.player.play(top, index, title) }
                    }
                    Heading("Albums")
                }
            }
            items(albums, key = { it.id }) { album -> AlbumTile(album, about = about(album), onLongClick = { model.albumMenu(album) }) { model.open(Page.OfAlbum(album)) } }
            if (alike.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Label("Similar artists", Modifier.padding(bottom = 6.dp), 18.sp, FontWeight.Bold)
                    alike.forEach { artist ->
                        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { model.open(Page.OfArtist(artist.name)) }, Alignment.CenterStart) {
                            Label(artist.name, size = 16.sp)
                        }
                    }
                }
            }
        }
    }
}

/** As wide as the page, in a grid that keeps a margin. */
private fun Modifier.bleeds() = layout { measurable, constraints ->
    val bleed = 16.dp.roundToPx()
    val row = measurable.measure(constraints.copy(minWidth = constraints.maxWidth + 2 * bleed, maxWidth = constraints.maxWidth + 2 * bleed))
    layout(constraints.maxWidth, row.height) { row.place(-bleed, 0) }
}

/** The top of a page full of songs that is not an album or a playlist, in the same style. */
@Composable
fun SongsHeader(
    model: AppModel, title: String, coverId: String?, lines: List<String>, songs: List<Song>,
    shuffle: () -> Unit, play: () -> Unit, playName: String, round: Boolean = false, menu: Boolean = true, first: @Composable () -> Unit = {},
) = Column {
    Header(title, coverId, model::back, lines = {
        lines.filter { it.isNotEmpty() }.forEach { Label(it, Modifier.padding(top = 4.dp), 14.5.sp, color = soft, lines = 2) }
    }, menu = {
        if (menu && songs.isNotEmpty()) IconButton(R.drawable.ic_more, "More for $title", { model.batch = Batch(title, songs) })
    }) { if (round) CoverArt(coverId, Modifier.clip(CircleShape)) else Mosaic(songs, corner = 10.dp) }
    if (songs.isNotEmpty()) Actions(shuffle, play, playName, first)
}

@Composable
fun SongsOf(model: AppModel, songs: List<Song>, from: String, head: (@Composable () -> Unit)? = null) {
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val now by model.player.now.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        if (head != null) item { head() }
        itemsIndexed(songs, key = { _, song -> song.id }) { index, song ->
            SongLine(model, song, copies[song.id], now?.song?.id == song.id) { model.player.play(songs, index, from) }
        }
    }
}

@Composable
fun MixScreen(model: AppModel, mix: Mix) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val home by model.home.collectAsStateWithLifecycle()
    // Playing a song changes most of these, and the list should not move under someone's thumb. Favourites follow the heart.
    var picked by remember { mutableStateOf<List<Song>?>(null) }
    if (picked == null) picked = home?.mixes?.get(mix)
    val songs = if (mix == Mix.FAVOURITES) remember(catalog) { catalog?.songs?.filter { it.favourite }.orEmpty() } else picked.orEmpty()
    SongsOf(model, songs, mix.label) {
        // The whole library is more than anyone queues, or should start to copy with one tap.
        val some = mix != Mix.EVERYTHING
        SongsHeader(
            model, mix.label, songs.firstNotNullOfOrNull { it.coverId }, if (songs.isEmpty()) emptyList() else listOf("${songs(songs.size)}, ${length(songs)}"), songs,
            { model.player.shuffled(songs, mix.label) }, { model.player.play(songs, 0, mix.label) },
            if (mix == Mix.FAVOURITES) "Play favourites" else "Play ${mix.label.lowercase()}", menu = some,
        ) { if (some) DownloadButton(model, mix.label, songs, copies) }
        if (songs.isEmpty() && mix == Mix.FAVOURITES) Message("No favourites yet")
        else if (songs.isEmpty() && home != null) Message("Nothing here")
    }
}

// --- Download button ---

@Composable
fun DownloadButton(
    model: AppModel,
    name: String,
    songs: List<Song>,
    copies: Map<String, PhoneCopy>,
    list: Playlist? = null,
    kept: Boolean = false,
) {
    // The progress notification needs asking for on newer phones. Downloads run either way.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val waiting by model.graph.downloads.waiting.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf(false) }
    val unique = remember(songs) { songs.distinctBy { it.id } }
    val mine = unique.mapNotNull { copies[it.id] }
    val done = mine.count { it.state == PhoneCopy.State.DONE }
    val failed = mine.any { it.state == PhoneCopy.State.FAILED }
    val moving = mine.any { it.state == PhoneCopy.State.WAITING || it.state == PhoneCopy.State.DOWNLOADING }
    val complete = done == unique.size && (list == null || kept)
    val text = when {
        complete -> "Downloaded"
        moving && waiting != null -> waiting.orEmpty()
        moving -> "$done of ${unique.size}"
        failed -> "Try again"
        else -> "Download"
    }
    Row(
        Modifier.height(48.dp).clip(RoundedCornerShape(24.dp)).background(Raised)
            .clickable(role = Role.Button) {
                if (complete || moving) {
                    removing = true
                } else {
                    if (Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                    model.graph.downloads.download(unique)
                    if (list != null) model.keep(list, true)
                    if (model.graph.downloads.full.value) model.say("Download limit reached")
                }
            }.padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(R.drawable.ic_download, null, color = if (complete) Accent else Paper, size = 22.dp)
        Label(text, Modifier.padding(start = 8.dp), 14.5.sp, FontWeight.SemiBold)
    }
    if (removing) Confirm(
        if (moving) "Stop and remove?" else "Remove from this phone?",
        "$name stays on your server." +
            if (kept) " New songs won’t download automatically." else "",
        "Remove", "Keep",
    ) { yes ->
        removing = false
        if (yes) model.removeCopies(unique, list)
    }
}
