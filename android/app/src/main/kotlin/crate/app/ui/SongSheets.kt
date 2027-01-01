package crate.app.ui

import crate.app.data.Recent
import crate.core.Catalog
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.material3.OutlinedTextField
import crate.app.data.PhoneCopy
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.Batch
import crate.app.Page
import crate.app.R
import crate.app.has
import crate.core.Album
import crate.core.Song
import crate.core.details
import crate.core.isVideo

/** A panel from the bottom. A tap beside it or Back closes it. */
@Composable
fun Sheet(close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    androidx.activity.compose.BackHandler { close() }
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.matchParentSize().background(Color(0xA0080C0E)).clickable(onClickLabel = "Close", onClick = close))
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .background(Raised).pointerInput(Unit) { detectTapGestures {} }
                .semantics { paneTitle = "Options" }.navigationBarsPadding().padding(top = 10.dp, bottom = 12.dp),
        ) {
            Box(Modifier.align(Alignment.CenterHorizontally).size(38.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(Color(0xFF6A645E)))
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
fun SheetRow(@DrawableRes icon: Int, text: String, end: String = "", color: Color = Paper, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().height(54.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 20.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Icon(icon, null, color = color)
    Label(text, Modifier.weight(1f).padding(horizontal = 16.dp), 16.5.sp, FontWeight.Medium)
    Label(end, size = 14.sp, color = Muted)
}

@Composable
fun SongSheets(model: AppModel) {
    model.menu?.let { SongMenuSheet(model) }
    model.batch?.let { BatchSheet(model, it) }
    model.adding?.let { AddSheet(model) }
    if (model.ordering) OrderSheet(model)
    model.details?.let { DetailsSheet(model, it) }
}

@Composable
private fun BatchSheet(model: AppModel, batch: Batch) {
    val close = { model.batch = null }
    Sheet(close) {
        Row(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            CoverArt(batch.coverId, Modifier.size(54.dp))
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Label(batch.name, size = 17.sp, weight = FontWeight.SemiBold)
                Label(songs(batch.songs.size), size = 14.sp, color = Muted)
            }
        }
        fun done() {
            if (batch.picked) model.selected = emptyList()
            close()
        }
        val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
        val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
        var more by remember { mutableStateOf(false) }
        if (!more) {
            SheetRow(R.drawable.ic_play_next, "Play next") { done(); model.player.playNext(batch.songs); model.say("Plays next") }
            SheetRow(R.drawable.ic_queue, "Add to queue") { done(); model.player.addToQueue(batch.songs); model.say("Added to the queue") }
            if (!batch.onPage) {
                SheetRow(R.drawable.ic_add_to_playlist, "Add to playlist") { done(); model.adding = batch.songs }
                val missing = batch.songs.filter { !it.isVideo && copies[it.id]?.state != PhoneCopy.State.DONE }
                if (missing.isNotEmpty()) {
                    SheetRow(R.drawable.ic_download, "Download", size(missing.sumOf { it.sizeBytes })) { done(); model.download(missing) }
                }
                batch.songs.map { it.albumArtist }.distinct().singleOrNull()?.takeIf { !batch.picked }?.let { artist ->
                    SheetRow(R.drawable.ic_artist, "Go to artist", artist.take(24)) { close(); model.open(Page.OfArtist(artist)) }
                }
                SheetRow(R.drawable.ic_more, "More") { more = true }
                return@Sheet
            }
        }
        SheetRow(R.drawable.ic_similar, "Play similar songs") { done(); model.moreLikeThese(batch.name, batch.songs) }
        val ids = batch.songs.filterNot { it.isVideo }.mapTo(mutableSetOf()) { it.id }
        if (ids.isNotEmpty()) {
            val left = choices.skipped.containsAll(ids)
            SheetRow(R.drawable.ic_shuffle, if (left) "Include in shuffle" else "Leave out of shuffle") {
                done()
                model.graph.settings.change { it.copy(skipped = if (left) it.skipped - ids else it.skipped + ids) }
                model.say(if (left) "Back in shuffle" else "Left out of shuffle")
            }
        }
        batch.songs.map { it.albumId to it.album }.distinct().singleOrNull()?.let { (id, album) ->
            if (!batch.picked && batch.name == album) SheetRow(R.drawable.ic_home, "Put on home screen") { done(); model.pin(Recent.Kind.ALBUM, id, album, batch.coverId) }
            SheetRow(R.drawable.ic_share, "Share") { done(); model.shareText("${batch.songs.first().albumArtist} - $album") }
        }
    }
}

@Composable
private fun SongMenuSheet(model: AppModel) {
    val menu = model.menu ?: return
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val song = catalog?.song(menu.song.id) ?: menu.song
    val close = { model.menu = null }
    Sheet(close) {
        Row(Modifier.padding(start = 20.dp, end = 6.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            CoverArt(song.coverId, Modifier.size(54.dp))
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Label(song.title, size = 17.sp, weight = FontWeight.SemiBold)
                Label(song.artist, size = 14.sp, color = Muted)
            }
            if (!song.isVideo) IconButton(
                if (song.favourite) R.drawable.ic_heart_full else R.drawable.ic_heart,
                if (song.favourite) "Remove from favourites" else "Add to favourites", { model.favourite(song) },
                color = if (song.favourite) Accent else Paper,
            )
        }
        var more by remember(menu) { mutableStateOf(false) }
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
            if (more) {
                MoreForSong(model, song, close)
                return@Column
            }
            SheetRow(R.drawable.ic_play_next, "Play next") { close(); model.player.playNext(listOf(song)); model.say("Plays next") }
            SheetRow(R.drawable.ic_queue, "Add to queue") { close(); model.player.addToQueue(listOf(song)); model.say("Added to the queue") }
            SheetRow(R.drawable.ic_add_to_playlist, "Add to playlist") { close(); model.adding = listOf(song) }
            if (menu.playlistId != null) {
                SheetRow(R.drawable.ic_close, "Remove from this playlist") { close(); model.removeFrom(menu.playlistId, menu.index, song.id) }
            }
            if (song.isVideo) {
                SheetRow(R.drawable.ic_plus, "Keep in my library") { close(); model.keepVideo(song) }
                SheetRow(R.drawable.ic_download, "Keep and download") { close(); model.keepVideo(song, download = true) }
                SheetRow(R.drawable.ic_check, "Select several") { close(); model.select(song) }
                return@Column
            }
            if (copies.has(song)) {
                SheetRow(R.drawable.ic_phone, "Remove from this phone", size(song.sizeBytes)) { close(); model.removeCopies(listOf(song)) }
            } else {
                SheetRow(R.drawable.ic_download, "Download", size(song.sizeBytes)) {
                    close()
                    model.graph.downloads.download(listOf(song))
                    if (model.graph.downloads.full.value) model.say("That doesn’t fit in your download limit")
                }
            }
            val album = catalog?.album(song.albumId) ?: Album(song.albumId, song.album, song.albumArtist, coverId = song.coverId)
            SheetRow(R.drawable.ic_album, "Go to album", song.album.take(24)) { model.open(Page.OfAlbum(album)) }
            SheetRow(R.drawable.ic_artist, "Go to artist", song.albumArtist.take(24)) { model.open(Page.OfArtist(song.albumArtist)) }
            SheetRow(R.drawable.ic_more, "More") { more = true }
        }
    }
}

/** What is wanted once in a while. */
@Composable
private fun MoreForSong(model: AppModel, song: Song, close: () -> Unit) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    SheetRow(R.drawable.ic_similar, "Play similar songs") { close(); model.moreLike(song) }
    SheetRow(R.drawable.ic_check, "Select several") { close(); model.select(song) }
    val skipped = song.id in choices.skipped
    SheetRow(R.drawable.ic_shuffle, if (skipped) "Include in shuffle" else "Leave out of shuffle") {
        close()
        model.graph.settings.change { it.copy(skipped = if (skipped) it.skipped - song.id else it.skipped + song.id) }
        model.say(if (skipped) "Back in shuffle" else "Left out of shuffle")
    }
    // The genre is the album's, which is what its page is made from.
    catalog?.genres?.firstOrNull { genre -> genre.albums.any { it.id == song.albumId } }?.let { genre ->
        SheetRow(R.drawable.ic_album, "Go to genre", genre.name.take(24)) { model.open(Page.OfGenre(genre.name)) }
    }
    SheetRow(R.drawable.ic_share, "Share") { close(); model.share(song) }
    SheetRow(R.drawable.ic_info, "Details", song.format?.uppercase().orEmpty()) { close(); model.details = song }
}

/** The song's file and its history, to read. */
@Composable
private fun DetailsSheet(model: AppModel, song: Song) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    Sheet({ model.details = null }) {
        Label(song.title, Modifier.padding(horizontal = 20.dp, vertical = 6.dp), 20.sp, FontWeight.Bold)
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
            catalog?.details(song).orEmpty().forEach { (name, value) ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 7.dp).semantics(mergeDescendants = true) {}) {
                    Label(name, Modifier.weight(1f), 15.sp, color = Muted)
                    Label(value, Modifier.weight(1.4f), 15.sp, lines = 3)
                }
            }
        }
    }
}

private const val FIND_LISTS = 8

@Composable
private fun AddSheet(model: AppModel) {
    val songs = model.adding ?: return
    val catalog by model.catalog.collectAsStateWithLifecycle()
    var naming by remember { mutableStateOf(false) }
    val close = { model.adding = null }
    if (naming) {
        AskName("New playlist", "", "Create") { name ->
            close()
            if (name != null) model.createPlaylist(name, songs)
        }
        return
    }
    Sheet(close) {
        Label("Add to playlist", Modifier.padding(horizontal = 20.dp, vertical = 6.dp), 20.sp, FontWeight.Bold)
        SheetRow(R.drawable.ic_plus, "New playlist") { naming = true }
        val own = catalog?.playlists.orEmpty().filter { it.editable }
        var find by remember { mutableStateOf("") }
        if (own.size > FIND_LISTS) OutlinedTextField(
            find, { find = it },
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).semantics { contentDescription = "Find a playlist" },
            placeholder = { Label("Find a playlist", color = Muted) }, singleLine = true,
            textStyle = TextStyle(fontFamily = Grotesk, fontSize = 17.sp),
        )
        // The ones played lately are the likeliest to be added to.
        val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
        val words = Catalog.plain(find)
        val lately = choices.recent.filter { it.kind == Recent.Kind.PLAYLIST }.map { it.id }
        val lists = own.filter { words.isEmpty() || words in Catalog.plain(it.name) }
            .sortedBy { lately.indexOf(it.id).let { at -> if (at < 0) lately.size else at } }
        LazyColumn(Modifier.heightIn(max = 420.dp)) {
            items(lists, key = { it.id }) { list ->
                val there = songs.size == 1 && songs[0].id in list.songIds
                Line(list.name, if (there) "Already has this song" else songs(list.songIds.size), { close(); model.addTo(list, songs) }) {
                    Mosaic(catalog?.songsOf(list).orEmpty())
                }
            }
        }
    }
}
