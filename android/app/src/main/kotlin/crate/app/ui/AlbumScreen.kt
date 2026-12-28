package crate.app.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AlbumPage
import crate.app.AppModel
import crate.app.R
import crate.app.data.PhoneCopy
import crate.core.Song

@Composable
fun AlbumScreen(model: AppModel, page: AlbumPage) {
    val album = page.album
    val songs = page.songs
    val tone = coverTone(album.coverId)
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val waitingForWifi by model.graph.downloads.waitingForWifi.collectAsStateWithLifecycle()
    val now by model.player.now.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf(false) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Column(Modifier.background(Brush.verticalGradient(0f to tone, 0.8f to tone.shade(0.5f), 1f to Ground)).statusBarsPadding()) {
                IconButton(R.drawable.ic_back, "Back", { model.pages.removeAt(model.pages.lastIndex) }, Modifier.padding(4.dp))
                Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), verticalAlignment = Alignment.Bottom) {
                    CoverArt(album.coverId, Modifier.size(156.dp), 10.dp)
                    Column(Modifier.weight(1f).padding(start = 16.dp)) {
                        Label(album.name, size = if (album.name.length > 24) 22.sp else 28.sp, weight = FontWeight.ExtraBold, lines = 4)
                        Label(album.artist, Modifier.padding(top = 8.dp), weight = FontWeight.SemiBold, lines = 2)
                        val count = if (songs.isEmpty()) album.songCount else songs.size
                        Label(
                            listOfNotNull(album.year?.toString(), if (count == 1) "1 song" else "$count songs").joinToString(", "),
                            Modifier.padding(top = 3.dp), 14.5.sp, color = Paper.copy(alpha = 0.8f),
                        )
                        songs.mapNotNull { it.format?.uppercase() }.distinct().singleOrNull()?.let {
                            Label(it, size = 14.5.sp, color = Paper.copy(alpha = 0.8f))
                        }
                    }
                }
            }
        }
        if (songs.isNotEmpty()) item {
            Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                DownloadButton(songs, copies, waitingForWifi, { model.graph.downloads.download(songs) }, { removing = true })
                Spacer(Modifier.weight(1f))
                IconButton(
                    R.drawable.ic_shuffle, "Shuffle", { model.player.play(songs, songs.indices.random(), true) },
                    Modifier.padding(end = 8.dp),
                )
                IconButton(R.drawable.ic_play, "Play album", { model.player.play(songs, 0) }, color = Ground, icon = 28.dp, size = 56.dp, fill = Paper)
            }
        }
        page.problem?.let { problem ->
            item {
                Column(Modifier.padding(16.dp)) {
                    Notice(problem, Modifier.fillMaxWidth())
                    TextButton({ model.load(album) }) { Label("Try again", weight = FontWeight.Bold) }
                }
            }
        }
        if (page.loading) item { Message("Fetching songs") }
        val discs = songs.map { it.disc }.distinct().size > 1
        itemsIndexed(songs, key = { _, song -> song.id }) { index, song ->
            if (discs && (index == 0 || songs[index - 1].disc != song.disc)) {
                Label("Disc ${song.disc}", Modifier.padding(start = 16.dp, top = 16.dp, bottom = 6.dp), 15.sp, FontWeight.Bold)
            }
            SongRow(song, album.artist, now?.songId == song.id, copies[song.id]) { model.player.play(songs, index) }
        }
    }

    if (removing) {
        AlertDialog(
            onDismissRequest = { removing = false },
            containerColor = Raised,
            title = { Label("Remove from this phone?", size = 20.sp, weight = FontWeight.Bold, lines = 2) },
            text = { Label("${album.name} stays on your server. You can download it again any time.", color = Muted, lines = 4) },
            confirmButton = {
                TextButton({ removing = false; model.graph.downloads.remove(songs) }) { Label("Remove", weight = FontWeight.Bold) }
            },
            dismissButton = { TextButton({ removing = false }) { Label("Keep") } },
        )
    }
}

@Composable
private fun SongRow(song: Song, albumArtist: String, current: Boolean, copy: PhoneCopy?, play: () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClickLabel = "Play", onClick = play)
        .padding(horizontal = 16.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Label(if (song.track > 0) "${song.track}" else "", Modifier.width(32.dp), 15.sp, color = if (current) Accent else Muted)
    Column(Modifier.weight(1f)) {
        Label(song.title, weight = FontWeight.SemiBold, color = if (current) Accent else Paper)
        if (song.artist != albumArtist) Label(song.artist, size = 14.sp, color = Muted)
    }
    when (copy?.state) {
        PhoneCopy.State.DONE -> androidx.compose.foundation.Image(
            androidx.compose.ui.res.painterResource(R.drawable.ic_on_phone), "On this phone", Modifier.padding(horizontal = 10.dp).size(16.dp),
        )
        PhoneCopy.State.FAILED -> Label("Failed", Modifier.padding(horizontal = 10.dp), 13.sp, color = Accent)
        PhoneCopy.State.DOWNLOADING -> Label("${(copy.fraction * 100).toInt()}%", Modifier.padding(horizontal = 10.dp), 13.sp, color = Muted)
        else -> Unit
    }
    Label(clock(song.durationMs), size = 14.sp, color = Muted)
}

@Composable
private fun DownloadButton(
    songs: List<Song>,
    copies: Map<String, PhoneCopy>,
    waitingForWifi: Boolean,
    download: () -> Unit,
    remove: () -> Unit,
) {
    // The progress notification needs asking for on newer phones. Downloads run either way.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val mine = songs.mapNotNull { copies[it.id] }
    val done = mine.count { it.state == PhoneCopy.State.DONE }
    val failed = mine.any { it.state == PhoneCopy.State.FAILED }
    val moving = mine.any { it.state == PhoneCopy.State.WAITING || it.state == PhoneCopy.State.DOWNLOADING }
    val text = when {
        done == songs.size -> "On this phone"
        moving && waitingForWifi -> "Waiting for Wi-Fi"
        moving -> "$done of ${songs.size} songs"
        failed -> "Try download again"
        else -> "Download"
    }
    Row(
        Modifier.height(48.dp).clip(RoundedCornerShape(24.dp)).background(Raised)
            .clickable(role = Role.Button) {
                if (done == songs.size || moving) {
                    remove()
                } else {
                    if (Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                    download()
                }
            }.padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(R.drawable.ic_download, null, color = if (done == songs.size) Accent else Paper, size = 22.dp)
        Box(Modifier.padding(start = 8.dp)) { Label(text, size = 14.5.sp, weight = FontWeight.SemiBold) }
    }
}
