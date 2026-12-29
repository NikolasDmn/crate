package crate.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.Page
import crate.app.R

/** Connecting this phone to a crate server, and what that server adds. */
@Composable
fun CrateScreen(model: AppModel) {
    val hub = model.graph.crate
    val server by hub.server.collectAsStateWithLifecycle()
    val extras by hub.extras.collectAsStateWithLifecycle()
    val session by model.graph.session.collectAsStateWithLifecycle()
    val tasks by hub.tasks.collectAsStateWithLifecycle()
    var leaving by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState())) {
        TopBar("Crate server", model::back)
        val crate = server
        if (crate == null) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Label(
                    "Only if you run one. It adds extras such as YouTube. Your music plays without it.\n\n" +
                        if (model.crateByCode) "In crate on the web, open Playlists and press Connect phone to get a code."
                        else "It knows you by the account you use here" + (session?.let { ", ${it.userName}" } ?: "") + ". There is nothing else to type.",
                    color = Muted, lines = 10,
                )
                Field("Crate address", model.crateAddress, { model.crateAddress = it }, KeyboardType.Uri, hint = "crate.example.com",
                    last = !model.crateByCode, onDone = model::connectCrate)
                if (model.crateByCode) Field("Code", model.crateCode, { model.crateCode = it }, KeyboardType.Text, last = true, onDone = model::connectCrate)
                model.crateProblem?.let { Notice(it, Modifier.fillMaxWidth().padding(top = 18.dp)) }
                val ready = model.crateAddress.isNotBlank() && (!model.crateByCode || model.crateCode.isNotBlank()) && !model.connecting
                Box(
                    Modifier.padding(vertical = 24.dp).fillMaxWidth().height(54.dp).clip(RoundedCornerShape(27.dp))
                        .background(if (ready) Paper else Track)
                        .clickable(enabled = ready, role = Role.Button, onClick = model::connectCrate).testTag("connect-crate"),
                    contentAlignment = Alignment.Center,
                ) {
                    Label(if (model.connecting) "Connecting" else "Connect", size = 17.sp, weight = FontWeight.Bold, color = if (ready) Ground else Muted)
                }
                Label(
                    if (model.crateByCode) "Use my account instead" else "Use a code instead",
                    Modifier.align(Alignment.CenterHorizontally).clip(RoundedCornerShape(24.dp))
                        .clickable(role = Role.Button) { model.crateByCode = !model.crateByCode }
                        .padding(horizontal = 20.dp, vertical = 14.dp).testTag("crate-by-code"),
                    16.sp, FontWeight.Bold,
                )
            }
            return@Column
        }
        Choice("Connected", crate.link.baseUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')) { leaving = true }
        if (extras.youtube || !extras.upgrades) Label(
            if (extras.youtube) "YouTube is on. Search shows songs from there below your own." else "Nothing extra is switched on there right now.",
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp), 15.sp, color = Muted, lines = 4,
        )
        if (extras.upgrades) Choice("FLAC upgrades", "Songs you play a lot that came from YouTube") { model.open(Page.Upgrades) }
        if (tasks.isNotEmpty()) Heading("On the way to your library")
        tasks.forEach { task ->
            Line(
                task.song.title, task.problem ?: "Being added",
                { if (task.problem != null) hub.keep(task.song) },
                end = { IconButton(R.drawable.ic_close, "Stop adding ${task.song.title}", { hub.drop(task) }, color = Muted, icon = 20.dp) },
            ) { CoverArt(task.song.coverId) }
        }
    }
    if (leaving) Confirm(
        "Disconnect?", "The extras go away on this phone. Songs already in your library stay.", "Disconnect", "Stay connected",
    ) { yes ->
        leaving = false
        if (yes) hub.disconnect()
    }
}
