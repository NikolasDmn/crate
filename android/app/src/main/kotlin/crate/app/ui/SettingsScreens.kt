package crate.app.ui

import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.BuildConfig
import crate.app.Page
import crate.app.data.Choices
import crate.app.data.PhoneCopy
import crate.app.data.Updates
import crate.app.has
import crate.app.play.Casting
import crate.core.Session

@Composable
fun DownloadsScreen(model: AppModel) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val copies by model.graph.downloads.copies.collectAsStateWithLifecycle()
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val waiting by model.graph.downloads.waiting.collectAsStateWithLifecycle()
    val full by model.graph.downloads.full.collectAsStateWithLifecycle()
    val free = LocalContext.current.filesDir.usableSpace
    val used by model.graph.downloads.used.collectAsStateWithLifecycle()
    val here = copies.values.filter { it.state == PhoneCopy.State.DONE }.sumOf { it.song.sizeBytes }
    val pending = copies.values.filter { it.state != PhoneCopy.State.DONE }.sortedBy { it.state.ordinal * -1 }
    val all = catalog

    fun change(how: (Choices) -> Choices) {
        model.graph.settings.change(how)
        model.graph.downloads.applySettings()
    }

    LazyColumn(Modifier.fillMaxSize().statusBarsPadding()) {
        item { TopBar("Downloads", model::back) }
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                val limit = choices.limitGb
                Row(verticalAlignment = Alignment.Bottom) {
                    Label(size(used), size = 32.sp, weight = FontWeight.ExtraBold)
                    Label(if (limit == null) "on this phone" else "of your $limit GB limit", Modifier.padding(start = 8.dp, bottom = 5.dp), 15.sp, color = Muted)
                }
                if (limit != null) Bar(used / (limit * 1e9f), Modifier.padding(top = 10.dp), 10, Accent)
                if (used > here) Label("${size(used - here)} of that is from your other servers", Modifier.padding(top = 8.dp), 14.5.sp, color = Muted)
                Label("${size(free)} free on this phone", Modifier.padding(top = 8.dp), 14.5.sp, color = Muted)
                if (full) Notice("Some songs were left out because the limit is reached. Raise it below, or remove something.", Modifier.fillMaxWidth().padding(top = 10.dp))
            }
        }
        if (pending.isNotEmpty()) {
            item { Heading(waiting ?: "Downloading now") }
            items(pending.take(5), key = { "d${it.song.id}" }) { copy ->
                Line(
                    copy.song.title, if (copy.state == PhoneCopy.State.FAILED) "Failed. Tap to try again" else copy.song.artist,
                    { if (copy.state == PhoneCopy.State.FAILED) model.graph.downloads.download(listOf(copy.song)) },
                    end = { Column(Modifier.padding(end = 16.dp)) { CopyMark(copy) } },
                ) { CoverArt(copy.song.coverId) }
            }
            if (pending.size > 5) item { Label("and ${songs(pending.size - 5)} more", Modifier.padding(16.dp), 14.5.sp, color = Muted) }
        }
        if (all != null) {
            val kept = all.playlists.filter { it.id in choices.kept }
            if (kept.isNotEmpty()) item { Heading("Kept up to date") }
            items(kept, key = { "p${it.id}" }) { PlaylistLine(model, all, it, copies, withSize = true) }
            val albums = all.albums.filter { album -> all.songsOf(album).let { songs -> songs.isNotEmpty() && songs.all { copies.has(it) } } }
            if (albums.isNotEmpty()) item { Heading("Albums") }
            items(albums, key = { "a${it.id}" }) { album ->
                val songs = all.songsOf(album)
                Line(album.name, "${songs(songs.size)}, ${size(songs.sumOf { it.sizeBytes })}", { model.open(Page.OfAlbum(album)) }) { CoverArt(album.coverId) }
            }
        }
        item { Heading("When to download") }
        item { Toggle("Only on Wi-Fi", "Waits until you’re connected", choices.wifiOnly) { on -> change { it.copy(wifiOnly = on) } } }
        item { Toggle("Only while charging", "Good for big playlists overnight", choices.chargingOnly) { on -> change { it.copy(chargingOnly = on) } } }
        item {
            val limits = listOf(8, 16, 32, 64, 128, null)
            Choice("Limit", choices.limitGb?.let { "$it GB" } ?: "No limit") {
                val next = limits[(limits.indexOf(choices.limitGb) + 1) % limits.size]
                change { it.copy(limitGb = next) }
            }
        }
    }
}

@Composable
fun OptionsScreen(model: AppModel) {
    val session by model.graph.session.collectAsStateWithLifecycle()
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val sync by model.graph.sync.state.collectAsStateWithLifecycle()
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val accounts by model.graph.accounts.collectAsStateWithLifecycle()
    var leaving by remember { mutableStateOf(false) }
    val unsent = model.graph.store.collectAsStateWithLifecycle().value?.waiting?.collectAsStateWithLifecycle()?.value

    LazyColumn(Modifier.fillMaxSize().statusBarsPadding()) {
        item { TopBar("Settings", model::back) }
        item { Heading("Playing") }
        item {
            val output by model.graph.outputs.now.collectAsStateWithLifecycle()
            val parts = listOfNotNull(
                "Even volume".takeIf { choices.evenVolume }, "Equaliser".takeIf { choices.tones[output.key]?.on == true },
                "${choices.speed}× speed".takeIf { choices.speed != 1f },
            )
            Choice("Sound", if (parts.isEmpty()) "Equaliser, even volume and speed" else parts.joinToString(", ")) { model.open(Page.Sound) }
        }
        item {
            Toggle("Keep the music going", "Adds similar songs from your library when the queue is about to end.", choices.goOn) { on ->
                model.graph.settings.change { it.copy(goOn = on) }
            }
        }
        item {
            Toggle(
                "Save mobile data", "Streams big files as MP3 when you’re not on Wi-Fi, about a fifth of the data. Albums that run together get small gaps.",
                choices.smallOnMobile,
            ) { on -> model.graph.settings.change { it.copy(smallOnMobile = on) } }
        }
        item {
            // Only on phones that can cast at all.
            val context = LocalContext.current
            if (remember { Casting.isPossible(context) }) Toggle(
                "Chromecast", "Shows a cast button in the player when one is on your Wi-Fi. It plays straight from your server, so it is given your sign-in there.",
                choices.cast,
            ) { on -> model.graph.settings.change { it.copy(cast = on) } }
        }
        item { Heading("Library") }
        item {
            val about = when {
                sync.running -> "Syncing now"
                sync.problem != null -> model.explain(sync.problem!!)
                unsent?.isEmpty == false -> "Some changes are waiting to be sent"
                else -> "${songs(catalog?.songs?.size ?: 0)}, up to date"
            }
            Choice("Sync now", about) { model.sync(everything = true) }
        }
        item { Choice("Downloads", "Storage, Wi-Fi and limits") { model.open(Page.Downloads) } }
        item {
            val crate by model.graph.crate.server.collectAsStateWithLifecycle()
            Choice("Crate server", if (crate == null) "Optional. Not connected" else "Connected") { model.open(Page.Crate) }
        }
        item {
            val extras by model.graph.crate.extras.collectAsStateWithLifecycle()
            if (extras.upgrades) Choice("FLAC upgrades", "Songs you play a lot that came from YouTube") { model.open(Page.Upgrades) }
        }
        item {
            val diaries by model.graph.diaries.connected.collectAsStateWithLifecycle()
            Choice("Share what you play", if (diaries.isEmpty()) "Optional. ListenBrainz or Last.fm" else diaries.keys.joinToString(" and ") { it.label }) { model.open(Page.Diary) }
        }
        item { Heading(if (accounts.size > 1) "Servers" else "Account") }
        if (accounts.size > 1) items(accounts, key = { "s${it.key}" }) { account ->
            Server(account.session, account.session == session) { model.switchTo(account) }
        }
        item { Choice("Add a server", "Another Jellyfin, Navidrome or Subsonic server, next to this one", model::addServer) }
        item { Choice("Sign out", "${session?.userName.orEmpty()} on ${session?.serverName.orEmpty()}") { leaving = true } }
        item { Heading("This app") }
        item { Update(model.graph.updates) }
        item {
            Toggle("Notice new builds", "Asks GitHub once a day. Nothing is installed until you say so.", choices.updates) { on ->
                model.graph.settings.change { it.copy(updates = on) }
            }
        }
        item {
            val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { it?.let(model::backUp) }
            Choice("Back up", "Favourite and self-filling playlists and your settings, into a file. No passwords.") {
                save.launch("crate-backup.json")
            }
        }
        item {
            val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(model::restore) }
            Choice("Restore a backup", "Takes the settings from the file and adds its playlists. None are removed.") {
                open.launch(arrayOf("*/*"))
            }
        }
        item { Label("crate ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", Modifier.padding(16.dp), 14.sp, color = Muted) }
    }
    if (leaving) Confirm(
        "Sign out?",
        "Downloads are removed from this phone. Nothing changes on your server." +
            if (unsent?.isEmpty == false) " Changes that were not sent yet are lost." else "",
        "Sign out", "Stay signed in",
    ) { yes ->
        leaving = false
        if (yes) model.signOut()
    }
}

@Composable
private fun Update(updates: Updates) {
    val state by updates.state.collectAsStateWithLifecycle()
    when (val now = state) {
        Updates.State.Newest -> Choice("Look for a new build", "This is number ${BuildConfig.VERSION_CODE}", updates::look)
        Updates.State.Looking -> Choice("Look for a new build", "Looking") {}
        is Updates.State.Ready -> Choice("Install build ${now.release.build}", "Your downloads and sign-in stay") { updates.install(now.release) }
        is Updates.State.Fetching -> Choice("Fetching build ${now.release.build}", "${(now.fraction * 100).toInt()} %") {}
        is Updates.State.Foreign -> Choice(
            "Build ${now.release.build} can’t go over this one",
            "It is signed with another key. Uninstall crate, then install it from this page. Downloads have to be fetched again.", updates::openPage,
        )
        is Updates.State.Failed -> Choice("Look for a new build", now.why, updates::look)
    }
}

@Composable
private fun Server(session: Session, on: Boolean, pick: () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 60.dp).selectable(on, role = Role.RadioButton, onClick = pick).padding(horizontal = 16.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f).padding(end = 12.dp)) {
        Label(session.serverName, weight = FontWeight.SemiBold)
        Label("${session.userName} at ${session.baseUrl.substringAfter("://").trimEnd('/')}", size = 14.sp, color = Muted, lines = 2)
    }
    RadioButton(on, null, colors = RadioButtonDefaults.colors(selectedColor = Accent, unselectedColor = Muted))
}

@Composable
internal fun Toggle(title: String, about: String, on: Boolean, change: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 60.dp).toggleable(on, role = Role.Switch, onValueChange = change).padding(horizontal = 16.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f).padding(end = 12.dp)) {
        Label(title, weight = FontWeight.SemiBold)
        Label(about, size = 14.sp, color = Muted, lines = 3)
    }
    Switch(
        on, null,
        colors = SwitchDefaults.colors(
            checkedTrackColor = Accent, checkedThumbColor = Paper, checkedBorderColor = Accent,
            uncheckedTrackColor = Track, uncheckedThumbColor = Paper, uncheckedBorderColor = Muted,
        ),
    )
}

@Composable
internal fun Choice(title: String, about: String, onClick: () -> Unit) = Column(
    Modifier.fillMaxWidth().heightIn(min = 60.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
) {
    Label(title, weight = FontWeight.SemiBold)
    Label(about, size = 14.sp, color = Muted, lines = 3)
}
