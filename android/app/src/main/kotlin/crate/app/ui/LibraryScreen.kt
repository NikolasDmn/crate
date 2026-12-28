package crate.app.ui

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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.R
import crate.app.data.albums
import crate.core.Album

@Composable
fun LibraryScreen(model: AppModel) {
    val all by model.graph.library.albums.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val session by model.graph.session.collectAsStateWithLifecycle()
    val onPhone = remember(copies) { copies.albums() }
    val phoneOnly = model.onlyOnPhone || (model.noServer && all == null)
    val shown = remember(all, onPhone, phoneOnly, model.filter) {
        val from = if (phoneOnly) onPhone else all.orEmpty()
        val wanted = model.filter.trim()
        if (wanted.isEmpty()) from else from.filter { it.name.contains(wanted, true) || it.artist.contains(wanted, true) }
    }
    var menu by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Label("Library", Modifier.weight(1f), 31.sp, FontWeight.ExtraBold)
            Box {
                IconButton(R.drawable.ic_more, "More", { menu = true })
                DropdownMenu(menu, { menu = false }, containerColor = Raised) {
                    DropdownMenuItem({ Label("Refresh") }, { menu = false; model.refresh() })
                    DropdownMenuItem({ Label("Sign out of ${session?.serverName.orEmpty()}") }, { menu = false; leaving = true })
                }
            }
        }
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().height(48.dp)
                .clip(RoundedCornerShape(14.dp)).background(Raised).padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(R.drawable.ic_search, null, size = 22.dp)
            Box(Modifier.weight(1f).padding(start = 10.dp)) {
                if (model.filter.isEmpty()) Label("Find an album or artist", size = 17.sp, color = Muted)
                BasicTextField(
                    model.filter, { model.filter = it },
                    Modifier.fillMaxWidth().semantics { contentDescription = "Find an album or artist" },
                    singleLine = true, cursorBrush = SolidColor(Accent),
                    textStyle = TextStyle(color = Paper, fontFamily = Grotesk, fontSize = 17.sp),
                )
            }
            if (model.filter.isNotEmpty()) IconButton(R.drawable.ic_close, "Clear", { model.filter = "" }, color = Muted, icon = 20.dp)
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip("All albums", !model.onlyOnPhone) { model.onlyOnPhone = false }
            Chip("On this phone", model.onlyOnPhone) { model.onlyOnPhone = true }
        }
        model.libraryProblem?.let {
            val text = if (model.noServer) "Can’t reach your server. What’s on this phone still plays." else it
            Notice(text, Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth())
        }
        when {
            shown.isNotEmpty() -> Albums(shown, model::open)
            model.refreshing && !phoneOnly && all == null -> Message("Fetching your albums")
            model.filter.isNotBlank() -> Message("Nothing called “${model.filter.trim()}” here.")
            phoneOnly -> Message("No downloads yet. Open an album and tap Download to keep it on this phone.")
            model.libraryProblem == null && !model.refreshing -> Message("Your server has no albums yet.")
        }
    }

    if (leaving) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            containerColor = Raised,
            title = { Label("Sign out?", size = 20.sp, weight = FontWeight.Bold) },
            text = { Label("Downloads are removed from this phone. Nothing changes on your server.", color = Muted, lines = 4) },
            confirmButton = { TextButton({ leaving = false; model.signOut() }) { Label("Sign out", weight = FontWeight.Bold) } },
            dismissButton = { TextButton({ leaving = false }) { Label("Stay signed in") } },
        )
    }
}

@Composable
private fun Albums(albums: List<Album>, open: (Album) -> Unit) = LazyVerticalGrid(
    columns = GridCells.Adaptive(100.dp),
    modifier = Modifier.fillMaxSize(),
    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
) {
    items(albums, key = { it.id }) { album ->
        Column(Modifier.clickable(role = Role.Button) { open(album) }) {
            CoverArt(album.coverId, Modifier.fillMaxWidth())
            Label(album.name, Modifier.padding(top = 6.dp), 14.sp, FontWeight.SemiBold)
            Label(album.artist, size = 13.sp, color = Muted)
        }
    }
}

@Composable
private fun Chip(text: String, on: Boolean, onClick: () -> Unit) = Box(
    Modifier.height(40.dp).clip(RoundedCornerShape(20.dp)).background(if (on) Paper else Raised)
        .clickable(role = Role.Tab, onClick = onClick).semantics { selected = on }.padding(horizontal = 14.dp),
    contentAlignment = Alignment.Center,
) { Label(text, size = 14.5.sp, weight = FontWeight.SemiBold, color = if (on) Ground else Paper) }

@Composable
fun Message(text: String) = Label(text, Modifier.padding(horizontal = 16.dp, vertical = 24.dp), color = Muted, lines = 5)
