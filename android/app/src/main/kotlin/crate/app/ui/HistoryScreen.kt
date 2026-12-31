package crate.app.ui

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
import crate.app.data.Listen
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
    val listens by produceState<List<Listen>?>(null) {
        value = withContext(Dispatchers.IO) { model.graph.history.read(model.graph.accountKey) }
    }
    // Songs that are no longer in the library are left out.
    val heard = remember(listens, catalog) { listens.orEmpty().mapNotNull { one -> catalog?.song(one.songId)?.let { one to it } } }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopBar("Listening history", model::back)
        if (listens != null && heard.isEmpty()) Message("Songs you listen to on this phone show up here.")
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            val songs = heard.map { it.second }
            var day: LocalDate? = null
            heard.forEachIndexed { index, (listen, song) ->
                val date = Instant.ofEpochMilli(listen.at).atZone(ZoneId.systemDefault()).toLocalDate()
                if (date != day) {
                    day = date
                    item(key = "day $date $index") { Heading(dayName(date)) }
                }
                item(key = "$index ${listen.at}") {
                    SongLine(model, song, copies[song.id], now?.song?.id == song.id) { model.player.play(songs, index, "History") }
                }
            }
        }
    }
}

private fun dayName(date: LocalDate): String = when (date) {
    LocalDate.now() -> "Today"
    LocalDate.now().minusDays(1) -> "Yesterday"
    else -> date.format(DateTimeFormatter.ofPattern("EEEE d MMMM"))
}
