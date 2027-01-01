package crate.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.core.Figures

@Composable
fun FiguresScreen(model: AppModel) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val figures = remember(catalog) { catalog?.let(Figures::of) }
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { TopBar("Library stats", model::back) }
        if (figures == null) {
            item { Message("Loading") }
            return@LazyColumn
        }
        item {
            Figure("Songs", "${figures.songs}")
            Figure("Albums", "${figures.albums}")
            Figure("Artists", "${figures.artists}")
            Figure("Playing time", "${figures.hours} h")
            Figure("Size", size(figures.bytes))
            Figure("Lossless", "${figures.lossless}")
            Figure("Never played", "${figures.neverPlayed}")
        }
        if (figures.formats.isNotEmpty()) item { Heading("Formats") }
        items(figures.formats, key = { it.first }) { (format, count) -> Figure(format, "$count") }
    }
}

@Composable
private fun Figure(name: String, value: String) =
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), Arrangement.SpaceBetween) {
        Label(name, size = 16.sp)
        Label(value, size = 16.sp, color = Muted)
    }
