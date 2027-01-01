package crate.app.ui

import crate.app.R
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.material3.TextButton
import crate.core.Stats
import crate.app.Page
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.core.Listen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun HistoryScreen(model: AppModel) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val now by model.player.now.collectAsStateWithLifecycle()
    // Read once: the list should not move under someone's thumb.
    var cleared by remember { mutableStateOf(0) }
    var asking by remember { mutableStateOf(false) }
    val listens by produceState<List<Listen>?>(null, cleared) {
        value = withContext(Dispatchers.IO) { model.graph.history.read(model.graph.accountKey) }
    }
    // Songs that are no longer in the library are left out.
    val heard = remember(listens, catalog) { listens.orEmpty().mapNotNull { one -> catalog?.song(one.songId)?.let { one to it } } }
    var span by rememberSaveable { mutableStateOf(Span.RECENT) }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopBar("Listening history", model::back) {
            if (heard.isNotEmpty()) IconButton(R.drawable.ic_close, "Clear history", { asking = true })
        }
        if (asking) Confirm("Clear listening history?", "Play counts on your server stay.", "Clear", "Keep") { clear ->
            asking = false
            if (clear) {
                model.graph.history.clear(model.graph.accountKey)
                cleared++
            }
        }
        // A month that is over, by its name.
        val month = remember { LocalDate.now().minusMonths(1).withDayOfMonth(1) }
        fun named(span: Span) = if (span == Span.LAST_MONTH) month.format(DateTimeFormatter.ofPattern("LLLL")) else span.label
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp)) {
            Span.entries.forEach { Chip(named(it), span == it) { span = it } }
        }
        if (listens != null && heard.isEmpty()) Message("Nothing played yet")
        val all = catalog
        if (span == Span.RECENT) LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            val songs = heard.map { it.second }
            var day: LocalDate? = null
            heard.forEachIndexed { index, (listen, song) ->
                val date = Instant.ofEpochMilli(listen.at).atZone(ZoneId.systemDefault()).toLocalDate()
                if (date != day) {
                    day = date
                    item(key = "day $date $index") {
                        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.Bottom) {
                            Heading(dayName(date), Modifier.weight(1f))
                            // That day again, in the order it was heard.
                            TextButton({
                                val again = heard.filter { Instant.ofEpochMilli(it.first.at).atZone(ZoneId.systemDefault()).toLocalDate() == date }
                                    .map { it.second }.asReversed()
                                model.player.play(again, 0, dayName(date))
                            }) { Label("Play", size = 14.5.sp, weight = FontWeight.SemiBold, color = Muted) }
                        }
                    }
                }
                item(key = "$index ${listen.at}") {
                    SongLine(model, song, copies[song.id], now?.song?.id == song.id) { model.player.play(songs, index, "History") }
                }
            }
        } else if (all != null && listens != null) {
            val stats = remember(listens, all, span) {
                val zone = ZoneId.systemDefault()
                fun start(day: LocalDate) = day.atStartOfDay(zone).toInstant().toEpochMilli()
                val times = if (span == Span.LAST_MONTH) start(month) until start(month.plusMonths(1))
                    else (span.days?.let { System.currentTimeMillis() - it * DAY_MS } ?: 0)..Long.MAX_VALUE
                Stats.of(listens.orEmpty().filter { it.at in times }.map { it.songId }, all)
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                val minutes = stats.durationMs / 60_000
                val time = if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"
                item {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Label("${plays(stats.plays)}, $time", Modifier.weight(1f).padding(vertical = 8.dp), 15.sp, color = Muted)
                        if (stats.songs.isNotEmpty()) IconButton(R.drawable.ic_share, "Share top songs", {
                            val top = stats.songs.take(10).mapIndexed { i, (song, _) -> "${i + 1}. ${song.artist} - ${song.title}" }
                            model.shareText("My top songs, ${if (span == Span.LAST_MONTH) named(span) else span.label.lowercase()}\n" + top.joinToString("\n"))
                        })
                    }
                }
                if (stats.artists.isNotEmpty()) item { Heading("Top artists") }
                items(stats.artists.take(5)) { (artist, count) ->
                    Line(artist.name, plays(count), { model.open(Page.OfArtist(artist.name)) }) {
                        CoverArt(artist.albums.firstNotNullOfOrNull { it.coverId }, corner = 23.dp)
                    }
                }
                if (stats.albums.isNotEmpty()) item { Heading("Top albums") }
                items(stats.albums.take(5)) { (album, count) ->
                    Line(album.name, "${album.artist}, ${plays(count)}", { model.open(Page.OfAlbum(album)) }) { CoverArt(album.coverId) }
                }
                if (stats.songs.isNotEmpty()) item {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Bottom) {
                        Heading("Top songs")
                        TextButton({ model.createPlaylist("Top songs, ${named(span)}", stats.songs.map { it.first }) }) {
                            Label("Save as playlist", size = 14.5.sp, weight = FontWeight.SemiBold, color = Muted)
                        }
                    }
                }
                itemsIndexed(stats.songs) { index, (song, count) ->
                    Line(song.title, "${song.artist}, ${plays(count)}", { model.player.play(stats.songs.map { it.first }, index, "Top songs") }) {
                        CoverArt(song.coverId)
                    }
                }
                if (stats.genres.isNotEmpty()) item { Heading("Top genres") }
                items(stats.genres.take(5)) { (genre, count) ->
                    Line(genre.name, plays(count), { model.open(Page.OfGenre(genre.name)) }) {
                        CoverArt(genre.albums.firstNotNullOfOrNull { it.coverId })
                    }
                }
            }
        }
    }
}

private enum class Span(val label: String, val days: Int?) {
    RECENT("Recent", null), WEEK("7 days", 7), MONTH("30 days", 30), LAST_MONTH("Last month", null), ALL("All time", null)
}

private const val DAY_MS = 24L * 60 * 60 * 1000

private fun plays(count: Int) = if (count == 1) "1 play" else "$count plays"

private fun dayName(date: LocalDate): String = when (date) {
    LocalDate.now() -> "Today"
    LocalDate.now().minusDays(1) -> "Yesterday"
    else -> date.format(DateTimeFormatter.ofPattern("EEEE d MMMM"))
}
