package crate.app.ui

import crate.core.ArtistOrder
import crate.core.ListOrder
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.R
import crate.app.Shelf
import crate.app.data.Choices
import crate.core.AlbumOrder
import crate.core.albumFilters
import crate.core.SongOrder

internal val Choices.album get() = AlbumOrder.entries.find { it.name == albumOrder } ?: AlbumOrder.NAME
internal val Choices.list get() = ListOrder.entries.find { it.name == listOrder } ?: ListOrder.NAME
internal val Choices.artist get() = ArtistOrder.entries.find { it.name == artistOrder } ?: ArtistOrder.NAME
internal val Choices.song get() = SongOrder.entries.find { it.name == songOrder } ?: SongOrder.TITLE

/** Picks how the albums or the songs of the library are listed. */
@Composable
fun OrderSheet(model: AppModel) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    Sheet({ model.ordering = false }) {
        if (model.shelf == Shelf.PLAYLISTS) {
            ListOrder.entries.forEach { order ->
                OrderRow(order.label, order == choices.list) {
                    model.ordering = false
                    model.graph.settings.change { it.copy(listOrder = order.name) }
                }
            }
        } else if (model.shelf == Shelf.ARTISTS) {
            ArtistOrder.entries.forEach { order ->
                OrderRow(order.label, order == choices.artist) {
                    model.ordering = false
                    model.graph.settings.change { it.copy(artistOrder = order.name) }
                }
            }
        } else if (model.shelf == Shelf.SONGS) {
            SongOrder.entries.forEach { order ->
                OrderRow(order.label, order == choices.song) {
                    model.ordering = false
                    model.graph.settings.change { it.copy(songOrder = order.name) }
                }
            }
        } else {
            val catalog by model.catalog.collectAsStateWithLifecycle()
            val filters = remember(catalog) { catalog?.albumFilters().orEmpty() }
            LazyColumn(Modifier.heightIn(max = 520.dp)) {
                items(AlbumOrder.entries) { order ->
                    OrderRow(order.label, order == choices.album) {
                        model.ordering = false
                        model.graph.settings.change { it.copy(albumOrder = order.name) }
                    }
                }
                item { Heading("Show") }
                items(filters) { filter ->
                    OrderRow(filter.label, filter == model.albumFilter) {
                        model.ordering = false
                        model.albumFilter = filter
                    }
                }
            }
        }
    }
}

@Composable
internal fun OrderRow(label: String, on: Boolean, pick: () -> Unit) = Box(Modifier.semantics { selected = on }) {
    if (on) SheetRow(R.drawable.ic_check, label, color = Accent, onClick = pick)
    else SheetRow(R.drawable.ic_check, label, color = androidx.compose.ui.graphics.Color.Transparent, onClick = pick)
}
