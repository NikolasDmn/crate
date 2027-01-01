package crate.app.ui

import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.foundation.layout.heightIn
import crate.app.data.Recent
import crate.core.Decade
import crate.core.playlists
import crate.core.artists
import crate.core.ArtistOrder
import crate.core.albumFilters
import crate.core.AlbumFilter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.Page
import crate.app.R
import crate.app.Shelf
import crate.app.data.PhoneCopy
import crate.app.has
import crate.core.AlbumOrder
import crate.core.SongOrder
import crate.core.filled
import crate.core.albums
import crate.core.songs
import crate.core.Artist
import crate.core.Catalog
import crate.core.Mix
import crate.core.Playlist
import kotlinx.coroutines.launch

@Composable
fun LibraryScreen(model: AppModel) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val sync by model.graph.sync.state.collectAsStateWithLifecycle()
    var naming by remember { mutableStateOf(false) }
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Label("Library", Modifier.weight(1f), 31.sp, FontWeight.ExtraBold)
            if (model.shelf == Shelf.PLAYLISTS) IconButton(R.drawable.ic_plus, "New playlist", { naming = true })
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp)) {
            Shelf.entries.forEach { Chip(it.label, model.shelf == it) { model.shelf = it } }
        }
        Row(Modifier.padding(horizontal = 16.dp).height(46.dp), verticalAlignment = Alignment.CenterVertically) {
            val order = when (model.shelf) {
                Shelf.ALBUMS -> choices.album.label
                Shelf.SONGS -> choices.song.label
                Shelf.PLAYLISTS -> choices.list.label
                Shelf.ARTISTS -> choices.artist.label
                else -> null
            }
            if (order != null) {
                Row(
                    Modifier.height(44.dp).clickable(role = Role.Button, onClickLabel = "Change the order") { model.ordering = true },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Label(order, size = 14.5.sp, weight = FontWeight.SemiBold)
                    Icon(R.drawable.ic_down, null, Modifier.padding(start = 4.dp), size = 18.dp)
                }
            } else if (sync.running) {
                Label("Syncing", size = 14.5.sp, color = Muted)
            }
            Spacer(Modifier.weight(1f))
            val color = if (model.onlyOnPhone) Accent else Muted
            Row(
                Modifier.height(44.dp).clickable(role = Role.Switch) { model.onlyOnPhone = !model.onlyOnPhone },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(R.drawable.ic_phone, null, color = color, size = 18.dp)
                Label("On this phone", Modifier.padding(start = 6.dp), 14.5.sp, FontWeight.SemiBold, color)
            }
            if (model.shelf == Shelf.SONGS) {
                IconButton(
                    R.drawable.ic_shuffle, "Shuffle songs",
                    { catalog?.let { all -> model.player.shuffled(all.songs.filter { !model.onlyOnPhone || copies.has(it) }, "your songs") } },
                    color = Muted, icon = 20.dp,
                )
            }
            if (model.shelf == Shelf.ALBUMS) {
                IconButton(
                    R.drawable.ic_filter, "Filter albums", { model.filtering = true },
                    color = if (model.albumFilter == AlbumFilter.All) Muted else Accent, icon = 20.dp,
                )
                val list = choices.albumsAsList
                IconButton(
                    R.drawable.ic_shuffle, "Shuffle albums", { catalog?.let { model.shuffleAlbums(it) } }, color = Muted, icon = 20.dp,
                )
                IconButton(
                    if (list) R.drawable.ic_grid else R.drawable.ic_list, if (list) "Show covers" else "Show as a list",
                    { model.graph.settings.change { it.copy(albumsAsList = !list) } }, color = Muted, icon = 20.dp,
                )
            }
        }
        val all = remember(catalog, copies.takeIf { model.onlyOnPhone }, model.onlyOnPhone) {
            val whole = catalog
            if (whole == null || !model.onlyOnPhone) return@remember whole
            val songs = whole.songs.filter { copies.has(it) }
            val albums = songs.mapTo(mutableSetOf()) { it.albumId }
            val ids = songs.mapTo(mutableSetOf()) { it.id }
            Catalog(whole.albums.filter { it.id in albums }, songs, whole.playlists.filter { list -> list.songIds.any { it in ids } })
        }
        if (all == null) {
            Message(sync.problem?.let { model.explain(it) } ?: "Loading")
            return@Column
        }
        when (model.shelf) {
            Shelf.PLAYLISTS -> Playlists(model, all, copies)
            Shelf.ALBUMS -> Albums(model, all, choices.album, choices.albumsAsList)
            Shelf.ARTISTS -> Artists(model, all, choices.artist)
            Shelf.SONGS -> Songs(model, all, copies, sync.running, choices.song)
            Shelf.GENRES -> Genres(model, all)
        }
    }
    if (model.filtering) Sheet({ model.filtering = false }) {
        val filters = remember(catalog) { catalog?.albumFilters().orEmpty() }
        LazyColumn(Modifier.heightIn(max = 420.dp)) {
            items(filters) { filter ->
                OrderRow(filter.label, filter == model.albumFilter) {
                    model.albumFilter = filter
                    model.filtering = false
                }
            }
        }
    }
    if (naming) AskName("New playlist", "", "Create") { name ->
        naming = false
        if (name != null) model.createPlaylist(name, emptyList())
    }
}

@Composable
private fun Nothing(model: AppModel, what: String) =
    Message(if (model.onlyOnPhone) "No downloaded $what" else "No $what yet.")

@Composable
private fun Playlists(model: AppModel, all: Catalog, copies: Map<String, PhoneCopy>) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val favourites = remember(all) { all.songs.count { it.favourite } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
        if (favourites > 0) item {
            Line("Favourite songs", songs(favourites), { model.open(Page.OfMix(Mix.FAVOURITES)) }) {
                Box(Modifier.size(46.dp).clip(RoundedCornerShape(6.dp)).background(Raised), Alignment.Center) {
                    Icon(R.drawable.ic_heart_full, null, color = Accent)
                }
            }
        }
        // These are worked out from what is shown, so with "On this phone" they hold only that.
        items(choices.smart, key = { "smart-${it.id}" }) { rules ->
            val songs = remember(all, rules) { all.filled(rules, System.currentTimeMillis()) }
            Line(rules.name, songs(songs.size) + ", automatic", { model.open(Page.OfSmart(rules.id)) }) { Mosaic(songs) }
        }
        // The latest started has the highest number.
        val played = choices.recent.filter { it.kind == Recent.Kind.PLAYLIST }.asReversed().mapIndexed { i, it -> it.id to i + 1 }.toMap()
        items(all.playlists(choices.list, played), key = { it.id }) { PlaylistLine(model, all, it, copies) }
        if (all.playlists.isEmpty() && favourites == 0 && choices.smart.isEmpty()) item { Nothing(model, "playlists") }
        item {
            Line("New smart playlist", "", { model.open(Page.Rules(null)) }) {
                Box(Modifier.size(46.dp).clip(RoundedCornerShape(6.dp)).background(Raised), Alignment.Center) {
                    Icon(R.drawable.ic_plus, null)
                }
            }
        }
        item {
            val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(model::importPlaylist) }
            Line("Import playlist", "M3U file", { open.launch(arrayOf("*/*")) }) {
                Box(Modifier.size(46.dp).clip(RoundedCornerShape(6.dp)).background(Raised), Alignment.Center) {
                    Icon(R.drawable.ic_download, null)
                }
            }
        }
    }
}

@Composable
fun PlaylistLine(model: AppModel, all: Catalog, list: Playlist, copies: Map<String, PhoneCopy>, withSize: Boolean = false) {
    val songs = remember(all, list) { all.songsOf(list) }
    val complete = songs.isNotEmpty() && songs.all { copies.has(it) }
    Line(
        list.name, if (withSize) "${songs(songs.size)}, ${size(songs.distinctBy { it.id }.sumOf { it.sizeBytes })}" else songs(songs.size), { model.open(Page.OfPlaylist(list.id)) },
        end = { Box(Modifier.padding(end = 18.dp)) { if (complete) CopyMark(copies[songs.first().id]) } },
    ) { Mosaic(songs) }
}

@Composable
private fun Albums(model: AppModel, all: Catalog, order: AlbumOrder, asList: Boolean) {
    if (all.albums.isEmpty()) return Nothing(model, "albums")
    val filter = model.albumFilter
    val albums = remember(all, order, filter) { all.albums(order).filter { filter.keeps(it, all) } }
    if (albums.isEmpty()) return Message("No albums in ${filter.label}")
    // A new order starts at its top.
    val state = key(order) { rememberLazyGridState() }
    val scope = rememberCoroutineScope()
    val letters = remember(albums) {
        when (order) {
            AlbumOrder.NAME -> marks(albums) { it.name }
            AlbumOrder.ARTIST -> marks(albums) { it.artist }
            else -> emptyMap()
        }
    }
    val end = if (letters.isEmpty()) 16.dp else 30.dp
    Box(Modifier.fillMaxSize()) {
        // The list is the same grid with one wide column, so both keep their place when one turns into the other.
        LazyVerticalGrid(
            if (asList) GridCells.Fixed(if (room() == Room.PHONE) 1 else 2) else GridCells.Adaptive(if (room() == Room.PHONE) 98.dp else 140.dp),
            Modifier.fillMaxSize(), state,
            contentPadding = PaddingValues(start = if (asList) 0.dp else 16.dp, end = if (asList) end - 16.dp else end, top = 2.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(if (asList) 0.dp else 14.dp),
        ) {
            items(albums, key = { it.id }) { album ->
                val open = { model.open(Page.OfAlbum(album)) }
                if (asList) {
                    Line(album.name, album.artist, open, onLongClick = { model.albumMenu(album) }) { CoverArt(album.coverId) }
                } else {
                    AlbumTile(album, onLongClick = { model.albumMenu(album) }, onClick = open)
                }
            }
        }
        Letters(letters, Modifier.align(Alignment.CenterEnd)) { scope.launch { state.scrollToItem(it) } }
    }
}

@Composable
private fun Artists(model: AppModel, all: Catalog, order: ArtistOrder) {
    if (all.artists.isEmpty()) return Nothing(model, "artists")
    val artists = remember(all, order) { all.artists(order) }
    val state = key(order) { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    val letters = remember(artists) { if (order == ArtistOrder.NAME) marks(artists) { it.name } else emptyMap() }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(end = 26.dp, bottom = 20.dp)) {
            items(artists, key = { it.name }) { ArtistLine(model, it) }
        }
        Letters(letters, Modifier.align(Alignment.CenterEnd)) { scope.launch { state.scrollToItem(it) } }
    }
}

@Composable
fun ArtistLine(model: AppModel, artist: Artist) {
    val count = artist.albums.size
    Line(artist.name, if (count == 1) "1 album" else "$count albums", { model.open(Page.OfArtist(artist.name)) }, onLongClick = { model.albumsMenu(artist.name, artist.albums) }) {
        CoverArt(artist.albums.firstNotNullOfOrNull { it.coverId }, corner = 23.dp)
    }
}

private const val AT_ONCE = 5_000

@Composable
private fun Songs(model: AppModel, all: Catalog, copies: Map<String, PhoneCopy>, syncing: Boolean, order: SongOrder) {
    if (all.songs.isEmpty()) return if (syncing) Message("Loading") else Nothing(model, "songs")
    val now by model.player.now.collectAsStateWithLifecycle()
    // Sorting tens of thousands of songs takes long enough to feel, so a large library is sorted off the screen's thread.
    var songs by remember(order) { mutableStateOf(if (all.songs.size <= AT_ONCE) all.songs(order) else emptyList()) }
    LaunchedEffect(all.songs, order) { songs = withContext(Dispatchers.Default) { all.songs(order) } }
    val state = key(order) { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    val letters = remember(songs) {
        when (order) {
            SongOrder.TITLE -> marks(songs) { it.title }
            SongOrder.ARTIST -> marks(songs) { it.artist }
            SongOrder.ALBUM -> marks(songs) { it.album }
            else -> emptyMap()
        }
    }
    // The list is left out until it has something in it, so that it keeps its place.
    if (songs.isEmpty()) return Message("Loading")
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(end = 26.dp, bottom = 20.dp)) {
            itemsIndexed(songs, key = { _, song -> song.id }) { index, song ->
                SongLine(model, song, copies[song.id], now?.song?.id == song.id) {
                    // A window around the song: a whole library is more queue than anyone needs.
                    val from = (index - 50).coerceAtLeast(0)
                    model.player.play(songs.subList(from, (index + 450).coerceAtMost(songs.size)), index - from, "your songs")
                }
            }
        }
        Letters(letters, Modifier.align(Alignment.CenterEnd)) { scope.launch { state.scrollToItem(it) } }
    }
}

@Composable
private fun Genres(model: AppModel, all: Catalog) {
    if (all.genres.isEmpty()) return Nothing(model, "genres")
    val decades = remember(all) { Decade.of(all.albums) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
        items(all.genres, key = { it.name }) { genre ->
            val count = genre.albums.size
            Line(genre.name, if (count == 1) "1 album" else "$count albums", { model.open(Page.OfGenre(genre.name)) }, onLongClick = { model.albumsMenu(genre.name, genre.albums) }) {
                CoverArt(genre.albums.firstNotNullOfOrNull { it.coverId })
            }
        }
        if (decades.isNotEmpty()) item { Heading("Decades") }
        items(decades, key = { "decade ${it.start}" }) { decade ->
            val count = decade.albums.size
            Line(decade.label, if (count == 1) "1 album" else "$count albums", { model.open(Page.OfDecade(decade.start)) }, onLongClick = { model.albumsMenu(decade.label, decade.albums) }) {
                CoverArt(decade.albums.firstNotNullOfOrNull { it.coverId })
            }
        }
    }
}

/** Where each first letter starts in a sorted list. Short lists get none. */
private fun <T> marks(items: List<T>, name: (T) -> String): Map<Char, Int> {
    if (items.size < 30) return emptyMap()
    val found = linkedMapOf<Char, Int>()
    items.forEachIndexed { i, item ->
        val first = Catalog.sortName(name(item)).firstOrNull()?.uppercaseChar() ?: '#'
        found.putIfAbsent(if (first.isLetter()) first else '#', i)
    }
    return found
}

/** The strip of letters at the side. Slide along it to fly through a long list. */
@Composable
private fun Letters(letters: Map<Char, Int>, modifier: Modifier, jump: (Int) -> Unit) {
    if (letters.isEmpty()) return
    val all = letters.keys.toList()
    val go by rememberUpdatedState(jump)
    var at by remember { mutableStateOf<Int?>(null) }
    Row(modifier.fillMaxHeight().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        at?.let {
            Box(Modifier.padding(end = 10.dp).size(58.dp).background(Paper, CircleShape), Alignment.Center) {
                Label("${all.getOrElse(it) { ' ' }}", size = 30.sp, weight = FontWeight.ExtraBold, color = Ground)
            }
        }
        // Screen readers scroll the list itself.
        Column(
            Modifier.width(28.dp).fillMaxHeight().clearAndSetSemantics {}.pointerInput(all) {
                awaitEachGesture {
                    fun move(y: Float) {
                        val next = (y / size.height * all.size).toInt().coerceIn(all.indices)
                        if (next != at) {
                            at = next
                            go(letters.getValue(all[next]))
                        }
                    }
                    val down = awaitFirstDown()
                    move(down.position.y)
                    verticalDrag(down.id) {
                        move(it.position.y)
                        it.consume()
                    }
                    at = null
                }
            },
            Arrangement.SpaceBetween, Alignment.CenterHorizontally,
        ) {
            // Every second or third letter when there is not room for all.
            val step = (all.size + 27) / 28
            all.filterIndexed { i, _ -> i % step == 0 }.forEach {
                Label("$it", size = 11.sp, weight = FontWeight.SemiBold, color = if (at?.let { i -> all[i] } == it) Paper else Muted)
            }
        }
    }
}
