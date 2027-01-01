package crate.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.Batch
import crate.app.Page
import crate.app.R
import crate.core.Catalog
import crate.core.Lasting
import crate.core.Listened
import crate.core.Smart
import crate.core.SongOrder
import crate.core.filled
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** A playlist made of rules. */
@Composable
fun SmartScreen(model: AppModel, id: String) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val rules = choices.smart.find { it.id == id }
    // Playing changes what the rules would pick, and the list should not move under someone's thumb.
    val songs = remember(rules, catalog == null) { if (rules == null) emptyList() else catalog?.filled(rules, System.currentTimeMillis()).orEmpty() }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopBar(rules?.name.orEmpty(), model::back) {
            if (songs.isNotEmpty()) IconButton(R.drawable.ic_more, "More for ${rules?.name}", { model.batch = Batch(rules?.name.orEmpty(), songs) })
        }
        if (rules == null) return@Column Message("Playlist not found")
        Row(Modifier.padding(horizontal = 4.dp)) {
            TextButton({ model.open(Page.Rules(id)) }) { Label("Edit rules", weight = FontWeight.SemiBold, color = Accent) }
            // What the rules pick today, kept as a playlist on the server.
            if (songs.isNotEmpty()) TextButton({ model.createPlaylist(rules.name, songs) }) {
                Label("Save as playlist", weight = FontWeight.SemiBold, color = Muted)
            }
        }
        if (songs.isEmpty()) return@Column Message("No matching songs")
        Actions({ model.player.shuffled(songs, rules.name) }, { model.player.play(songs, 0, rules.name) }, "Play ${rules.name}") {
            DownloadButton(model, rules.name, songs, copies)
        }
        SongsOf(model, songs, rules.name)
    }
}

/** Writes the rules of a playlist that fills itself. */
@Composable
fun RulesScreen(model: AppModel, id: String?) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    var written by rememberSaveable(id) {
        val kept = model.graph.settings.choices.value.smart.find { it.id == id }
        mutableStateOf(Json.encodeToString(kept ?: Smart(UUID.randomUUID().toString())))
    }
    val rules = Json.decodeFromString<Smart>(written)
    fun change(to: Smart) { written = Json.encodeToString(to) }
    val all: Catalog? = catalog
    val count = remember(all, rules) { all?.filled(rules, System.currentTimeMillis())?.size ?: 0 }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopBar(if (id == null) "New playlist" else "Rules", model::back) {
            TextButton({ model.save(rules.copy(name = rules.name.trim())) }, enabled = rules.name.isNotBlank()) {
                Label("Save", weight = FontWeight.Bold, color = if (rules.name.isNotBlank()) Paper else Muted)
            }
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Field("Name", rules.name) { change(rules.copy(name = it)) }
            Label(
                songs(count) + ", on this phone only",
                Modifier.padding(horizontal = 16.dp, vertical = 6.dp), 14.sp, color = Muted, lines = 3,
            )
            Picks("Genre", listOf<String?>(null) + all?.genres.orEmpty().map { it.name }, rules.genre, { it ?: "Any" }) { change(rules.copy(genre = it)) }
            Field("Artist", rules.artist) { change(rules.copy(artist = it)) }
            val decades = all?.albums.orEmpty().mapNotNull { album -> album.year?.takeIf { it > 0 }?.let { it / 10 * 10 } }.distinct().sortedDescending()
            if (decades.isNotEmpty()) Picks("Released", listOf<Int?>(null) + decades, rules.decade, { if (it == null) "Any time" else "${it}s" }) { change(rules.copy(decade = it)) }
            Picks("Added", listOf(0, 30, 90, 365), rules.addedDays, { if (it == 0) "Any time" else if (it == 365) "Last year" else "Last $it days" }) { change(rules.copy(addedDays = it)) }
            Picks("Played", Listened.entries.map { it.name }, rules.heard, { Listened.valueOf(it).label }) { change(rules.copy(heard = it)) }
            Picks("Song length", Lasting.entries.map { it.name }, rules.lasting, { Lasting.valueOf(it).label }) { change(rules.copy(lasting = it)) }
            Toggle("Favourites only", "", rules.favourites) { change(rules.copy(favourites = it)) }
            Toggle("Not in any playlist", "", rules.unlisted) { change(rules.copy(unlisted = it)) }
            Toggle("Lossless only", "", rules.lossless) { change(rules.copy(lossless = it)) }
            Picks(
                "Order", listOf(Smart.SHUFFLED) + SongOrder.entries.map { it.name }, rules.order,
                { name -> SongOrder.entries.find { it.name == name }?.label ?: "Shuffled daily" },
            ) { change(rules.copy(order = it)) }
            Picks("Length", listOf(25, 50, 100, 500), rules.limit, { "Up to $it" }) { change(rules.copy(limit = it)) }
            if (id != null) TextButton({ model.delete(rules) }, Modifier.padding(horizontal = 4.dp, vertical = 12.dp)) {
                Label("Delete playlist", weight = FontWeight.SemiBold, color = Accent)
            }
        }
    }
}

@Composable
private fun Field(name: String, value: String, change: (String) -> Unit) = OutlinedTextField(
    value, change, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).semantics { contentDescription = name },
    label = { Label(name, color = Muted) }, singleLine = true, textStyle = TextStyle(fontFamily = Grotesk, fontSize = 17.sp),
    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
)

/** One rule: its name and the things it can be, side by side. */
@Composable
private fun <T> Picks(title: String, all: List<T>, on: T, label: (T) -> String, pick: (T) -> Unit) = Column(Modifier.padding(top = 10.dp)) {
    Label(title, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), 14.5.sp, FontWeight.SemiBold)
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
        all.forEach { Chip(label(it), it == on) { pick(it) } }
    }
}
