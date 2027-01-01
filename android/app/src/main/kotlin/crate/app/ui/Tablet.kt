package crate.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.Page
import crate.app.R
import crate.app.SongMenu
import crate.app.play.NowPlaying
import crate.core.isVideo

/** How much space the window gives. A phone on its side is still a phone. */
enum class Room {
    PHONE,

    /** A tablet held upright, or an open foldable: the tabs move to the side. */
    SIDE,

    /** A tablet on its side: the playlists and the player stay in view. */
    WIDE,
}

@Composable
fun room(): Room {
    val window = LocalWindowInfo.current.containerSize
    val (width, height) = with(LocalDensity.current) { window.width.toDp() to window.height.toDp() }
    return when {
        height < 480.dp || width < 600.dp -> Room.PHONE
        width < 1000.dp -> Room.SIDE
        else -> Room.WIDE
    }
}

/** The tabs at the side, with the playlists below them when there is room. */
@Composable
fun SideBar(model: AppModel, room: Room) {
    val wide = room == Room.WIDE
    Column(Modifier.fillMaxHeight().width(if (wide) 236.dp else 88.dp).systemBarsPadding().padding(top = 12.dp)) {
        tabs.forEach { (tab, icon, name) ->
            val on = model.tab == tab
            val color = if (on) Paper else Muted
            val weight = if (on) FontWeight.Bold else FontWeight.Medium
            val box = Modifier.padding(horizontal = 8.dp, vertical = 2.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(if (on) Raised else Ground).clickable(role = Role.Tab) { model.go(tab) }
                .semantics { selected = on }.testTag("tab-$name")
            if (wide) Row(box.height(50.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, color = color)
                Label(name, Modifier.padding(start = 14.dp), weight = weight, color = color)
            } else Column(box.height(66.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                Icon(icon, null, color = color)
                Label(name, Modifier.padding(top = 4.dp), 13.sp, weight, color)
            }
        }
        if (wide) Playlists(model)
    }
}

@Composable
private fun Playlists(model: AppModel) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val all = catalog ?: return
    if (all.playlists.isEmpty()) return
    Heading("Playlists")
    LazyColumn(Modifier.fillMaxSize().testTag("side-playlists"), contentPadding = PaddingValues(bottom = 16.dp)) {
        items(all.playlists, key = { it.id }) { list ->
            val open = (model.pages.lastOrNull() as? Page.OfPlaylist)?.id == list.id
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button) {
                    model.pages.clear()
                    model.open(Page.OfPlaylist(list.id))
                }.padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Mosaic(all.songsOf(list), Modifier.size(40.dp))
                Label(list.name, Modifier.padding(start = 12.dp), 15.sp, if (open) FontWeight.Bold else FontWeight.Medium, lines = 2)
            }
        }
    }
}

/** The playing song beside the page, with what comes next. */
@Composable
fun NowPane(model: AppModel, now: NowPlaying) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val queue by model.player.queue.collectAsStateWithLifecycle()
    val tone = coverTone(now.song.coverId)
    val song = catalog?.song(now.song.id) ?: now.song
    LazyColumn(
        Modifier.fillMaxHeight().width(348.dp).systemBarsPadding().padding(top = 8.dp, end = 8.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(18.dp)).background(Brush.verticalGradient(listOf(tone, tone.shade(0.4f)))).testTag("now-pane"),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            Column(Modifier.padding(horizontal = 20.dp).padding(top = 20.dp)) {
                Box(Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Open player", role = Role.Button) { model.playerOpen = true }) {
                    CoverArt(song.coverId, Modifier.fillMaxWidth(), 12.dp)
                }
                Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Label(song.title, size = 21.sp, weight = FontWeight.Bold, lines = 2)
                        Label(song.artist, Modifier.padding(top = 2.dp), 15.5.sp, color = Paper.copy(alpha = 0.82f))
                        speaker(now)?.let { Label(it, Modifier.padding(top = 2.dp), 14.sp, FontWeight.SemiBold) }
                    }
                    IconButton(R.drawable.ic_more, "More for the playing song", { model.menu = SongMenu(song) })
                }
                Progress(model, now)
                Transport(model, now)
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), Arrangement.SpaceBetween) {
                    IconButton(R.drawable.ic_lyrics, "Lyrics", { model.playerOpen = true; model.lyricsOpen = true })
                    IconButton(R.drawable.ic_sound, "Sound", { model.playerOpen = true; model.soundOpen = true })
                    if (!song.isVideo) IconButton(
                        if (song.favourite) R.drawable.ic_heart_full else R.drawable.ic_heart,
                        if (song.favourite) "Remove from favourites" else "Add to favourites", { model.favourite(song) },
                    )
                    CastButton(model, now)
                    IconButton(R.drawable.ic_queue, "Queue", { model.playerOpen = true; model.queueOpen = true })
                }
            }
        }
        val next = queue.upcoming.take(30)
        if (next.isNotEmpty()) item { Heading("Up next") }
        items(next, key = { it.entry }) { entry ->
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = "Play", role = Role.Button) { model.player.jumpTo(entry) }
                    .padding(horizontal = 20.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoverArt(entry.song.coverId, Modifier.size(40.dp))
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Label(entry.song.title, size = 15.sp, weight = FontWeight.SemiBold)
                    Label(entry.song.artist, size = 14.sp, color = Paper.copy(alpha = 0.75f))
                }
            }
        }
    }
}
