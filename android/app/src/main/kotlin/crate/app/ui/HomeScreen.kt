package crate.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.Wall
import crate.app.Page
import crate.app.R
import crate.app.data.Choices
import crate.app.data.Recent
import crate.app.data.Updates
import crate.app.has
import crate.app.play.NowPlaying
import crate.core.Album
import crate.core.Artist
import crate.core.Catalog
import crate.core.Mix
import crate.core.Playlist
import crate.core.Song

/** The rows of the first page, in their order. [usual] ones are there until someone picks. */
private enum class HomeRow(val label: String, val usual: Boolean = false) {
    JUMP("Jump back in", true), PLAYLISTS("Playlists", true), ADDED("Recently added", true), MIXES("Mixes", true), PLAYED("Recently played"),
    HEARTED("Favourite albums"), HEARTED_ARTISTS("Favourite artists"), RELEASED("New releases"),
    FORGOTTEN("Not heard lately"), ARTISTS("Artists you play most"), UNHEARD("Never played"),
}

/** Whoever turned rows off before there was a short list keeps exactly what they had. */
private fun Choices.homeRows(): Set<String> = rows
    ?: if (hiddenRows.isEmpty()) HomeRow.entries.filter { it.usual }.mapTo(mutableSetOf()) { it.name }
    else HomeRow.entries.mapTo(mutableSetOf()) { it.name } - hiddenRows

@Composable
fun HomeRowsScreen(model: AppModel) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { TopBar("Home screen", model::back) }
        items(HomeRow.entries) { row ->
            Toggle(row.label, "", row.name in choices.homeRows()) { on ->
                model.graph.settings.change { it.copy(rows = if (on) it.homeRows() + row.name else it.homeRows() - row.name) }
            }
        }
    }
}

@Composable
fun HomeScreen(model: AppModel) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val now by model.player.now.collectAsStateWithLifecycle()
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val sync by model.graph.sync.state.collectAsStateWithLifecycle()
    val update by model.graph.updates.state.collectAsStateWithLifecycle()
    val home by model.home.collectAsStateWithLifecycle()
    val all = catalog
    val room = room()
    val across = if (room == Room.PHONE) 2 else 3

    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(bottom = 20.dp)) {
        item {
            Row(Modifier.padding(start = 16.dp, end = 6.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.ic_logo), null, Modifier.size(24.dp))
                Label("crate", Modifier.weight(1f).padding(start = 9.dp).semantics { heading() }, 22.sp, FontWeight.ExtraBold)
                IconButton(R.drawable.ic_download, "Downloads", { model.open(Page.Downloads) })
                IconButton(R.drawable.ic_settings, "Settings", { model.open(Page.Options) })
            }
        }
        (update as? Updates.State.Ready)?.let { ready ->
            item {
                Label(
                    "Update to build ${ready.release.build}",
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { model.open(Page.Options) }.padding(horizontal = 16.dp, vertical = 14.dp),
                    15.sp, FontWeight.SemiBold, Muted,
                )
            }
        }
        sync.problem?.let { problem ->
            item {
                val text = if (sync.noServer) "Offline. Showing downloads." else model.explain(problem)
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Raised)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(R.drawable.ic_offline, null, size = 20.dp)
                    Label(text, Modifier.padding(start = 10.dp), 15.sp, lines = 3)
                }
            }
        }
        now?.takeIf { !it.isPlaying && room != Room.WIDE }?.let { item { Resume(model, it) } }
        if (all == null) {
            item { Message(if (sync.problem == null) "Loading" else "Library not loaded") }
            return@LazyColumn
        }
        val picked = choices.homeRows()
        fun shows(row: HomeRow) = row.name in picked
        val here = { album: Album -> !sync.noServer || all.songsOf(album).any { copies.has(it) } }
        val hereList = { list: Playlist -> !sync.noServer || all.songsOf(list).any { copies.has(it) } }
        val jump = jumpBackIn(all, choices.recent, here, hereList)
        if (jump.isNotEmpty() && shows(HomeRow.JUMP)) {
            item { Heading(if (sync.noServer) "On this phone" else "Jump back in") }
            items(jump.chunked(across)) { pair ->
                Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), Arrangement.spacedBy(8.dp)) {
                    pair.forEach { JumpTile(model, all, it, Modifier.weight(1f)) }
                    repeat(across - pair.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        val lists = all.playlists.filter { it.songIds.isNotEmpty() && hereList(it) }
        val loved = lists.filter { model.isLoved(it, choices.loved) }
        val shown = loved.ifEmpty { lists.filter { it !in jump } }.take(14)
        if (shown.isNotEmpty() && shows(HomeRow.PLAYLISTS)) {
            item { Heading(if (loved.isEmpty()) "Your playlists" else "Favourite playlists") }
            item { Tiles(shown, { it.id }) { PlaylistTile(model, all, it) } }
        }
        val rows = home ?: return@LazyColumn
        if (shows(HomeRow.ADDED)) albums(model, if (sync.noServer) "Downloaded albums" else "Recently added", rows.added, Wall.ADDED.takeUnless { sync.noServer })
        if (rows.mixes.isNotEmpty() && shows(HomeRow.MIXES)) {
            item { Heading("Mixes") }
            item { Tiles(rows.mixes.entries.toList(), { it.key }) { (mix, songs) -> MixTile(mix, songs) { model.open(Page.OfMix(mix)) } } }
        }
        if (rows.played.isNotEmpty() && shows(HomeRow.PLAYED)) {
            item {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Bottom) {
                    Heading("Recently played")
                    Box(
                        Modifier.padding(end = 8.dp, bottom = 2.dp).clip(RoundedCornerShape(12.dp))
                            .clickable(onClickLabel = "Open listening history") { model.open(Page.History) }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                    ) { Label("History", size = 14.5.sp, weight = FontWeight.SemiBold, color = Muted) }
                }
            }
            item { AlbumRow(model, rows.played) }
        }
        if (shows(HomeRow.HEARTED)) albums(model, "Favourite albums", rows.hearted, Wall.HEARTED)
        if (rows.heartedArtists.isNotEmpty() && shows(HomeRow.HEARTED_ARTISTS)) {
            item { Heading("Favourite artists") }
            item { Tiles(rows.heartedArtists, { it.name }) { ArtistTile(it) { model.open(Page.OfArtist(it.name)) } } }
        }
        if (shows(HomeRow.RELEASED)) albums(model, "New releases", rows.released, Wall.RELEASED)
        if (shows(HomeRow.FORGOTTEN)) albums(model, "Not heard lately", rows.forgotten)
        if (rows.artists.isNotEmpty() && shows(HomeRow.ARTISTS)) {
            item { Heading("Artists you play most") }
            item { Tiles(rows.artists, { it.name }) { ArtistTile(it) { model.open(Page.OfArtist(it.name)) } } }
        }
        if (shows(HomeRow.UNHEARD)) albums(model, "Never played", rows.unheard, Wall.UNPLAYED)
        item {
            TextButton({ model.open(Page.HomeRows) }, Modifier.padding(start = 4.dp, top = 16.dp)) { Label("Choose rows", size = 14.5.sp, weight = FontWeight.SemiBold, color = Muted) }
        }
    }
}

private fun LazyListScope.albums(model: AppModel, title: String, albums: List<Album>, all: Wall? = null) {
    if (albums.isEmpty()) return
    item {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Bottom) {
            Heading(title)
            if (all != null) Box(
                Modifier.padding(end = 8.dp, bottom = 2.dp).clip(RoundedCornerShape(12.dp))
                    .clickable(onClickLabel = "See all of ${title.lowercase()}") { model.open(Page.OfWall(all)) }
                    .padding(horizontal = 10.dp, vertical = 10.dp),
            ) { Label("See all", size = 14.5.sp, weight = FontWeight.SemiBold, color = Muted) }
        }
    }
    item { AlbumRow(model, albums) }
}

@Composable
private fun <T> Tiles(all: List<T>, key: (T) -> Any, tile: @Composable (T) -> Unit) {
    val width = tileWidth()
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(all, key = key) { Box(Modifier.width(width)) { tile(it) } }
    }
}

@Composable
private fun PlaylistTile(model: AppModel, catalog: Catalog, list: Playlist) {
    val songs = remember(catalog, list) { catalog.songsOf(list) }
    Tile(list.name, songs(list.songIds.size), { model.open(Page.OfPlaylist(list.id)) }) { Mosaic(songs, Modifier.fillMaxWidth()) }
}

@Composable
private fun MixTile(mix: Mix, songs: List<Song>, open: () -> Unit) =
    Tile(mix.label, songs(songs.size), open) { Mosaic(songs, Modifier.fillMaxWidth()) }

@Composable
private fun ArtistTile(artist: Artist, open: () -> Unit) =
    Tile(artist.name, null, open) { CoverArt(artist.albums.firstNotNullOfOrNull { it.coverId }, Modifier.fillMaxWidth().clip(CircleShape)) }

@Composable
private fun Tile(name: String, about: String?, open: () -> Unit, picture: @Composable () -> Unit) =
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open)) {
        picture()
        Label(name, Modifier.padding(top = 6.dp), 14.sp, FontWeight.SemiBold)
        about?.let { Label(it, size = 13.sp, color = Muted) }
    }

private fun jumpBackIn(
    catalog: Catalog, recent: List<Recent>, album: (Album) -> Boolean, playlist: (Playlist) -> Boolean,
): List<Any> {
    val lists = catalog.playlists.associateBy { it.id }
    val played = recent.mapNotNull {
        when (it.kind) {
            Recent.Kind.ALBUM -> catalog.album(it.id)?.takeIf(album)
            Recent.Kind.PLAYLIST -> lists[it.id]?.takeIf(playlist)
        }
    }
    return played.distinct().take(6)
}

@Composable
private fun JumpTile(model: AppModel, catalog: Catalog, what: Any, modifier: Modifier) {
    val name = if (what is Album) what.name else (what as Playlist).name
    Row(
        modifier.height(56.dp).clip(RoundedCornerShape(8.dp)).background(Raised)
            .clickable(role = Role.Button) { model.open(if (what is Album) Page.OfAlbum(what) else Page.OfPlaylist((what as Playlist).id)) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(56.dp)) {
            if (what is Album) CoverArt(what.coverId, corner = 0.dp) else Mosaic(catalog.songsOf(what as Playlist), corner = 0.dp)
        }
        Label(name, Modifier.padding(horizontal = 10.dp), 14.5.sp, FontWeight.SemiBold, lines = 2)
    }
}

@Composable
private fun Resume(model: AppModel, now: NowPlaying) {
    val tone = coverTone(now.song.coverId)
    val position = position(model, now).longValue
    Row(
        Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(Brush.linearGradient(listOf(tone, tone.shade(0.6f))))
            .clickable(onClickLabel = "Open player") { model.playerOpen = true }.padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverArt(now.song.coverId, Modifier.size(104.dp), 8.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            val soft = Paper.copy(alpha = 0.82f)
            Label("Continue listening", size = 14.sp, color = soft)
            Label(now.song.title, Modifier.padding(top = 3.dp), 19.sp, FontWeight.Bold, lines = 2)
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 10.dp)) {
                    Bar(if (now.durationMs > 0) position.toFloat() / now.durationMs else 0f)
                    Label("${clock(now.durationMs - position)} left", Modifier.padding(top = 5.dp), 14.sp, color = soft)
                }
                IconButton(R.drawable.ic_play, "Resume", model.player::toggle, color = Ground, fill = Paper)
            }
        }
    }
}

@Composable
private fun tileWidth() = if (room() == Room.PHONE) 138.dp else 172.dp

@Composable
fun AlbumRow(model: AppModel, albums: List<Album>) {
    val width = tileWidth()
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(albums, key = { it.id }) { album -> AlbumTile(album, Modifier.width(width), onLongClick = { model.albumMenu(album) }) { model.open(Page.OfAlbum(album)) } }
    }
}

@Composable
fun AlbumTile(album: Album, modifier: Modifier = Modifier, about: String = album.artist, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) =
    Column(modifier.combinedClickable(role = Role.Button, onLongClick = onLongClick, onClick = onClick)) {
        CoverArt(album.coverId, Modifier.fillMaxWidth())
        Label(album.name, Modifier.padding(top = 6.dp), 14.sp, FontWeight.SemiBold)
        Label(about, size = 13.sp, color = Muted)
    }
