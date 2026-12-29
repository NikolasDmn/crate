package crate.app.ui

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import crate.app.Page
import crate.app.R
import crate.app.data.Recent
import crate.app.data.Updates
import crate.app.has
import crate.app.play.NowPlaying
import crate.core.Album
import crate.core.Catalog
import crate.core.Playlist

@Composable
fun HomeScreen(model: AppModel) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val now by model.player.now.collectAsStateWithLifecycle()
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val sync by model.graph.sync.state.collectAsStateWithLifecycle()
    val update by model.graph.updates.state.collectAsStateWithLifecycle()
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
                    "Build ${ready.release.build} is ready to install",
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { model.open(Page.Options) }.padding(horizontal = 16.dp, vertical = 14.dp),
                    15.sp, FontWeight.SemiBold, Muted,
                )
            }
        }
        sync.problem?.let { problem ->
            item {
                val text = if (sync.noServer) "Can’t reach your server. Here’s what’s on this phone." else model.explain(problem)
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
            item { Message(if (sync.problem == null) "Fetching your music" else "Your library isn’t on this phone yet.") }
            return@LazyColumn
        }
        val here = { album: Album -> !sync.noServer || all.songsOf(album).any { copies.has(it) } }
        val hereList = { list: Playlist -> !sync.noServer || all.songsOf(list).any { copies.has(it) } }
        val jump = jumpBackIn(all, choices.recent, here, hereList)
        if (jump.isNotEmpty()) {
            item { Heading(if (sync.noServer) "On this phone" else "Jump back in") }
            items(jump.chunked(across)) { pair ->
                Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), Arrangement.spacedBy(8.dp)) {
                    pair.forEach { JumpTile(model, all, it, Modifier.weight(1f)) }
                    repeat(across - pair.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        val fresh = all.albums.sortedByDescending { it.added }.filter(here).take(14)
        if (fresh.isNotEmpty()) {
            item { Heading(if (sync.noServer) "Albums you downloaded" else "Recently added") }
            item { AlbumRow(model, fresh) }
        }
    }
}

// Playlists first when nothing has been played yet, so the page is useful from the start.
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
    return (played + catalog.playlists.filter { it.songIds.isNotEmpty() }.filter(playlist)).distinct().take(6)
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
    val position = position(model, now)
    Row(
        Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(Brush.linearGradient(listOf(tone, tone.shade(0.6f))))
            .clickable(onClickLabel = "Open player") { model.playerOpen = true }.padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverArt(now.song.coverId, Modifier.size(104.dp), 8.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            val soft = Paper.copy(alpha = 0.82f)
            Label("Pick up where you left off", size = 14.sp, color = soft)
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
fun AlbumRow(model: AppModel, albums: List<Album>) {
    val width = if (room() == Room.PHONE) 138.dp else 172.dp
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(albums, key = { it.id }) { album -> AlbumTile(album, Modifier.width(width)) { model.open(Page.OfAlbum(album)) } }
    }
}

@Composable
fun AlbumTile(album: Album, modifier: Modifier = Modifier, about: String = album.artist, onClick: () -> Unit) =
    Column(modifier.clickable(role = Role.Button, onClick = onClick)) {
        CoverArt(album.coverId, Modifier.fillMaxWidth())
        Label(album.name, Modifier.padding(top = 6.dp), 14.sp, FontWeight.SemiBold)
        Label(about, size = 13.sp, color = Muted)
    }
