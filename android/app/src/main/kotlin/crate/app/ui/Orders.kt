package crate.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import crate.core.SongOrder

internal val Choices.album get() = AlbumOrder.entries.find { it.name == albumOrder } ?: AlbumOrder.NAME
internal val Choices.song get() = SongOrder.entries.find { it.name == songOrder } ?: SongOrder.TITLE

/** Picks how the albums or the songs of the library are listed. */
@Composable
fun OrderSheet(model: AppModel) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    Sheet({ model.ordering = false }) {
        if (model.shelf == Shelf.SONGS) {
            SongOrder.entries.forEach { order ->
                OrderRow(order.label, order == choices.song) {
                    model.ordering = false
                    model.graph.settings.change { it.copy(songOrder = order.name) }
                }
            }
        } else {
            AlbumOrder.entries.forEach { order ->
                OrderRow(order.label, order == choices.album) {
                    model.ordering = false
                    model.graph.settings.change { it.copy(albumOrder = order.name) }
                }
            }
        }
    }
}

@Composable
private fun OrderRow(label: String, on: Boolean, pick: () -> Unit) = Box(Modifier.semantics { selected = on }) {
    if (on) SheetRow(R.drawable.ic_check, label, color = Accent, onClick = pick)
    else SheetRow(R.drawable.ic_check, label, color = androidx.compose.ui.graphics.Color.Transparent, onClick = pick)
}
