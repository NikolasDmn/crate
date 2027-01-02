package crate.app.ui

import kotlinx.coroutines.ensureActive
import crate.core.Catalog
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.TextButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.Page
import crate.app.R
import crate.core.Found
import crate.core.ServerError
import crate.core.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private enum class Kind(val label: String) { ALL("All"), SONGS("Songs"), ALBUMS("Albums"), ARTISTS("Artists"), PLAYLISTS("Playlists") }

@Composable
fun SearchScreen(model: AppModel) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val now by model.player.now.collectAsStateWithLifecycle()
    var kind by rememberSaveable { mutableStateOf(Kind.ALL) }
    var found by remember { mutableStateOf(Found()) }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(model.typed, catalog, kind) {
        val all = catalog ?: return@LaunchedEffect
        found = withContext(Dispatchers.Default) { all.search(model.typed, if (kind == Kind.ALL) 6 else 200) }
    }

    // Words in the lyrics the phone has: those looked at before, and those of downloads.
    var sung by remember { mutableStateOf<List<Pair<Song, String>>>(emptyList()) }
    LaunchedEffect(model.typed.trim(), catalog) {
        sung = emptyList()
        val words = Catalog.plain(model.typed)
        val all = catalog ?: return@LaunchedEffect
        if (words.length < 4) return@LaunchedEffect
        delay(300) // until typing pauses
        sung = withContext(Dispatchers.IO) {
            all.songs.asSequence().mapNotNull { song ->
                ensureActive()
                model.graph.savedLyrics(song.id)?.firstOrNull { words in Catalog.plain(it.text) }?.let { song to it.text }
            }.take(20).toList()
        }
    }

    // Only with a crate server that has YouTube switched on.
    val extras by model.graph.crate.extras.collectAsStateWithLifecycle()
    var videos by remember { mutableStateOf<Result<List<Song>>?>(null) }
    LaunchedEffect(model.typed.trim(), extras) {
        videos = null
        val typed = model.typed.trim()
        val crate = model.graph.crate.server.value
        if (!extras.youtube || crate == null || typed.length < 2) return@LaunchedEffect
        delay(500) // until typing pauses
        videos = try {
            Result.success(crate.searchVideos(typed))
        } catch (e: ServerError) {
            Result.failure(e)
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        Label("Search", Modifier.padding(start = 16.dp, top = 8.dp), 31.sp, FontWeight.ExtraBold)
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().height(50.dp)
                .clip(RoundedCornerShape(14.dp)).background(Raised).padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(R.drawable.ic_search, null, size = 22.dp)
            Box(Modifier.weight(1f).padding(start = 10.dp)) {
                if (model.typed.isEmpty()) Label("Songs, albums, artists, playlists", size = 17.sp, color = Muted)
                BasicTextField(
                    model.typed, { model.typed = it },
                    Modifier.fillMaxWidth().semantics { contentDescription = "Search your music" },
                    singleLine = true, cursorBrush = SolidColor(Accent),
                    textStyle = TextStyle(color = Paper, fontFamily = Grotesk, fontSize = 17.sp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { model.rememberSearch(); keyboard?.hide() }),
                )
            }
            if (model.typed.isNotEmpty()) IconButton(R.drawable.ic_close, "Clear search", { model.typed = "" }, color = Muted, icon = 20.dp)
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp),
        ) { Kind.entries.forEach { Chip(it.label, kind == it) { kind = it } } }

        val all = catalog
        if (model.typed.isBlank()) return@Column Searches(model)
        if (all == null) return@Column
        val songs = found.songs.takeIf { kind == Kind.ALL || kind == Kind.SONGS }.orEmpty()
        val albums = found.albums.takeIf { kind == Kind.ALL || kind == Kind.ALBUMS }.orEmpty()
        val artists = found.artists.takeIf { kind == Kind.ALL || kind == Kind.ARTISTS }.orEmpty()
        val playlists = found.playlists.takeIf { kind == Kind.ALL || kind == Kind.PLAYLISTS }.orEmpty()
        val lines = sung.takeIf { kind == Kind.ALL || kind == Kind.SONGS }.orEmpty()
        val nothing = songs.isEmpty() && albums.isEmpty() && artists.isEmpty() && playlists.isEmpty() && lines.isEmpty()
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
            if (nothing) item { Message("No results for “${model.typed.trim()}”") }
            if (playlists.isNotEmpty()) item { Heading("Playlists") }
            items(playlists, key = { "p${it.id}" }) { list -> PlaylistLine(model, all, list, copies) }
            if (artists.isNotEmpty()) item { Heading("Artists") }
            items(artists, key = { "a${it.name}" }) { ArtistLine(model, it) }
            if (albums.isNotEmpty()) item { Heading("Albums") }
            items(albums, key = { "b${it.id}" }) { album ->
                Line(album.name, album.artist, { model.open(Page.OfAlbum(album)) }) { CoverArt(album.coverId) }
            }
            if (songs.isNotEmpty()) item {
                Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.Bottom) {
                    Heading("Songs", Modifier.weight(1f))
                    if (songs.size > 1) {
                        val from = "Search: ${model.typed.trim()}"
                        TextButton({ model.player.play(songs, 0, from) }) {
                            Label("Play all", size = 14.5.sp, weight = FontWeight.SemiBold, color = Muted)
                        }
                        TextButton({ model.player.shuffled(songs, from) }) {
                            Label("Shuffle", size = 14.5.sp, weight = FontWeight.SemiBold, color = Muted)
                        }
                    }
                }
            }
            items(songs, key = { "s${it.id}" }) { song ->
                SongLine(model, song, copies[song.id], now?.song?.id == song.id) { model.play(song) }
            }
            if (lines.isNotEmpty()) item { Heading("Lyrics") }
            items(lines, key = { "l${it.first.id}" }) { (song, line) ->
                Line(song.title, "${song.artist}: $line", { model.play(song) }) { CoverArt(song.coverId) }
            }
            if (extras.youtube && model.typed.trim().length > 1 && (kind == Kind.ALL || kind == Kind.SONGS)) {
                item { Heading("On YouTube") }
                val answer = videos
                if (answer == null) item { Message("Searching") }
                else answer.onFailure { item { Message("YouTube search unavailable") } }
                    .onSuccess { found -> if (found.isEmpty()) item { Message("No results") } }
                val results = answer?.getOrNull().orEmpty()
                itemsIndexed(results, key = { _, song -> song.id }) { at, song ->
                    SongLine(model, song, null, now?.song?.id == song.id) { model.playVideos(results, at) }
                }
            }
        }
    }
}

/** What was searched for before, one tap from being searched again. */
@Composable
private fun Searches(model: AppModel) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    if (choices.searches.isEmpty()) return
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
        item { Heading("Recent") }
        items(choices.searches, key = { it }) { typed ->
            Row(
                Modifier.fillMaxWidth().height(52.dp).clickable(role = Role.Button, onClickLabel = "Search again") { model.typed = typed }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(R.drawable.ic_search, null, color = Muted, size = 20.dp)
                Label(typed, Modifier.weight(1f).padding(start = 14.dp), 16.5.sp)
                IconButton(R.drawable.ic_close, "Forget $typed", { model.graph.settings.change { it.copy(searches = it.searches - typed) } }, color = Muted, icon = 18.dp)
            }
        }
        item {
            TextButton({ model.graph.settings.change { it.copy(searches = emptyList()) } }, Modifier.padding(horizontal = 4.dp)) {
                Label("Clear recent searches", weight = FontWeight.SemiBold, color = Muted)
            }
        }
    }
}
