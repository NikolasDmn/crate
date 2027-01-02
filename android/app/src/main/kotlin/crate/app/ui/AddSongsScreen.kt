package crate.app.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.R
import crate.core.Similar
import crate.core.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Songs for one playlist, found by name or picked from what goes with it. It stays open while they are added. */
@Composable
fun AddSongsScreen(model: AppModel, id: String) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val all = catalog
    val list = all?.playlists?.firstOrNull { it.id == (model.graph.store.value?.settled(id) ?: id) }
    if (all == null || list == null) {
        Message("Playlist not found")
        return
    }
    var typed by rememberSaveable(id) { mutableStateOf("") }
    val there = remember(list) { list.songIds.toSet() }
    // Worked out once, so the rows stay where they are while songs are added from them.
    val suggested = remember(id, all.songs.size) { Similar.pick(all, list.songIds.mapNotNull(all::song).shuffled(), emptyList(), 30, emptySet()) }
    // Off the screen's thread: a large library takes long enough to hold up the typing.
    var found by remember(id) { mutableStateOf<List<Song>?>(null) }
    LaunchedEffect(all, typed) { found = if (typed.isBlank()) null else withContext(Dispatchers.Default) { all.search(typed, 50).songs } }

    LazyColumn(Modifier.fillMaxSize().statusBarsPadding()) {
        item { TopBar("Add songs", model::back) }
        item {
            OutlinedTextField(
                typed, { typed = it },
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).semantics { contentDescription = "Find songs to add" },
                placeholder = { Label("Find songs", color = Muted) }, singleLine = true,
            )
        }
        if (found == null && suggested.isNotEmpty()) item { Heading("Suggestions") }
        if (found?.isEmpty() == true) item { Message("No results") }
        items(found ?: suggested, key = { it.id }) { song ->
            val added = song.id in there
            Line(
                song.title, if (added) "In ${list.name}" else song.artist, { if (!added) model.addTo(list, listOf(song)) },
                end = { Icon(if (added) R.drawable.ic_check else R.drawable.ic_plus, null, Modifier.padding(end = 20.dp), Muted, 22.dp) },
            ) { CoverArt(song.coverId) }
        }
    }
}
