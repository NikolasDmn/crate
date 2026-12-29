package crate.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.R
import crate.core.CrateServer
import crate.core.ServerError
import crate.core.Song
import crate.core.Upgrade
import crate.core.UpgradeStep
import crate.core.Upgrades
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Songs played a lot that came from YouTube, and asking the crate server for a better copy. */
@Composable
fun UpgradesScreen(model: AppModel) {
    val crate by model.graph.crate.server.collectAsStateWithLifecycle()
    val catalog by model.catalog.collectAsStateWithLifecycle()
    var list by remember { mutableStateOf<Upgrades?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val server = crate

    suspend fun run(act: suspend (CrateServer) -> Upgrades): Boolean = try {
        list = act(server ?: throw ServerError.Failed("This phone isn’t connected to crate."))
        problem = null
        true
    } catch (e: ServerError.Unreachable) {
        problem = "Can’t reach your crate server."
        false
    } catch (e: ServerError.Gone) {
        problem = "FLAC upgrades are switched off on your crate server."
        false
    } catch (e: ServerError) {
        problem = model.explain(e)
        false
    }

    fun step(song: Upgrade, step: UpgradeStep) {
        scope.launch {
            val done = run { it.upgrade(song.id, step) }
            if (done && step == UpgradeStep.NOT_NOW) model.say("Hidden until you’ve played it more") { step(song, UpgradeStep.BRING_BACK) }
        }
    }

    val looking = list?.asked?.any { it.state == Upgrade.State.LOOKING } == true
    LaunchedEffect(server, looking) {
        if (list == null) run { it.upgrades() }
        while (looking) {
            delay(5_000)
            run { it.upgrades() }
        }
    }

    // The same song in the library, for its cover and to play it.
    val known = remember(catalog) { catalog?.songs.orEmpty().associateBy { it.title.lowercase() to it.artist.lowercase() } }
    fun own(song: Upgrade): Song? = known[song.title.lowercase() to song.artist.lowercase()]

    LazyColumn(Modifier.fillMaxSize().statusBarsPadding()) {
        item { TopBar("FLAC upgrades", model::back) }
        problem?.let { item { Notice(it, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) } }
        val all = list
        if (all == null) {
            if (problem == null) item { Message("Looking") }
            return@LazyColumn
        }
        if (all.asked.isNotEmpty()) item { Heading("Asked for") }
        items(all.asked, key = { "a${it.id}" }) { song ->
            Column {
                Entry(model, song, own(song), stateOf(song))
                song.note?.takeIf { song.state != Upgrade.State.DONE }?.let {
                    Label(it, Modifier.padding(start = 74.dp, end = 16.dp), 14.sp, color = Muted, lines = 4)
                }
                Row(Modifier.padding(start = 62.dp)) {
                    if (song.state == Upgrade.State.UNSURE) {
                        Action("Yes, get it") { scope.launch { run { it.confirm(song.id, right = true) } } }
                        Action("No") { scope.launch { run { it.confirm(song.id, right = false) } } }
                    }
                    if (song.state == Upgrade.State.STUCK) {
                        Action("Try again") { step(song, UpgradeStep.GET) }
                        Action("Back to the list") { step(song, UpgradeStep.TO_LIST) }
                    }
                }
            }
        }
        if (all.open.isNotEmpty()) {
            item { Heading("You play these a lot") }
            item {
                Label(
                    if (all.canAsk) "They came from YouTube. A FLAC takes the song’s place in every playlist once it has arrived and matches."
                    else "They came from YouTube. Add a FLAC to your library and crate can swap it in.",
                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), 15.sp, color = Muted, lines = 4,
                )
            }
        }
        items(all.open, key = { "o${it.id}" }) { song ->
            Entry(model, song, own(song), "${song.plays} plays") {
                if (all.canAsk) Action("Get FLAC") { step(song, UpgradeStep.GET) }
                IconButton(R.drawable.ic_close, "Not now, ${song.title}", { step(song, UpgradeStep.NOT_NOW) }, color = Muted, icon = 20.dp)
            }
        }
        if (all.asked.isEmpty() && all.open.isEmpty()) item { Message("Nothing to upgrade. A song shows up here once you’ve played it often.") }
    }
}

@Composable
private fun Entry(model: AppModel, song: Upgrade, own: Song?, about: String, end: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {}) =
    Line(song.title, listOf(song.artist, about).filter { it.isNotEmpty() }.joinToString(", "), { own?.let(model::play) }, end = end) { CoverArt(own?.coverId) }

@Composable
private fun Action(name: String, act: () -> Unit) = TextButton(act) { Label(name, size = 15.sp, weight = FontWeight.Bold) }

private fun stateOf(song: Upgrade) = when (song.state) {
    Upgrade.State.OPEN -> "${song.plays} plays"
    Upgrade.State.LOOKING -> "on its way"
    Upgrade.State.UNSURE -> "is this the right one?"
    Upgrade.State.STUCK -> "needs you"
    Upgrade.State.DONE -> "now a FLAC"
}
