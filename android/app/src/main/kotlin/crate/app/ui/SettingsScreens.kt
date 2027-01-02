package crate.app.ui

import crate.core.Catalog
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyRow
import crate.core.AutoKeep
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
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
import androidx.compose.ui.platform.testTag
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
import crate.app.data.WeeklyBackup
import crate.app.SettingsPart
import crate.core.Session
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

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
    var bySize by rememberSaveable { mutableStateOf(false) }
    // Goes through the whole library, so not at every step of a download.
    val done = remember(copies) { copies.values.filter { it.state == PhoneCopy.State.DONE }.mapTo(mutableSetOf()) { it.song.id } }
    val albums = remember(all, done) {
        all?.albums.orEmpty().filter { album -> all?.songsOf(album).orEmpty().let { songs -> songs.isNotEmpty() && songs.all { it.id in done } } }
    }
    val listed = remember(albums, bySize) {
        if (bySize) albums.sortedByDescending { album -> all?.songsOf(album).orEmpty().sumOf { it.sizeBytes } }
        else albums.sortedBy { Catalog.sortName(it.name) }
    }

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
                if (full) Notice("Limit reached. Some songs were skipped.", Modifier.fillMaxWidth().padding(top = 10.dp))
            }
        }
        if (pending.isNotEmpty()) {
            item { Heading(waiting ?: "Downloading now") }
            items(pending.take(5), key = { "d${it.song.id}" }) { copy ->
                Line(
                    copy.song.title, if (copy.state == PhoneCopy.State.FAILED) "Failed. Tap to retry" else copy.song.artist,
                    { if (copy.state == PhoneCopy.State.FAILED) model.graph.downloads.download(listOf(copy.song)) },
                    end = { Column(Modifier.padding(end = 16.dp)) { CopyMark(copy) } },
                ) { CoverArt(copy.song.coverId) }
            }
            val failed = pending.filter { it.state == PhoneCopy.State.FAILED }
            if (failed.size > 1) item {
                TextButton({ model.graph.downloads.download(failed.map { it.song }) }, Modifier.padding(horizontal = 4.dp)) {
                    Label("Retry all ${failed.size} failed", weight = FontWeight.Bold)
                }
            }
            if (pending.size > 5) item { Label("and ${songs(pending.size - 5)} more", Modifier.padding(16.dp), 14.5.sp, color = Muted) }
        }
        item { Heading("Download automatically") }
        item {
            Toggle("Favourites", "Songs and albums with a heart", AutoKeep.FAVOURITES in choices.kept) {
                model.keepSet(AutoKeep.FAVOURITES, it)
            }
        }
        item {
            Toggle("Newest albums", "The latest ${AutoKeep.NEWEST_ALBUMS}", AutoKeep.NEWEST in choices.kept) { model.keepSet(AutoKeep.NEWEST, it) }
        }
        item {
            Toggle("Most played", "Your top ${AutoKeep.TOP_SONGS} songs", AutoKeep.MOST_PLAYED in choices.kept) {
                model.keepSet(AutoKeep.MOST_PLAYED, it)
            }
        }
        if (all != null) items(all.playlists.filter { it.id in choices.kept }, key = { "p${it.id}" }) {
            PlaylistLine(model, all, it, copies, withSize = true)
        }
        item { Heading("When to download") }
        item { Toggle("Only on Wi-Fi", "", choices.wifiOnly) { on -> change { it.copy(wifiOnly = on) } } }
        item { Toggle("Only while charging", "", choices.chargingOnly) { on -> change { it.copy(chargingOnly = on) } } }
        item {
            val limits = listOf(8, 16, 32, 64, 128, null)
            Choice("Limit", choices.limitGb?.let { "$it GB" } ?: "No limit") {
                val next = limits[(limits.indexOf(choices.limitGb) + 1) % limits.size]
                change { it.copy(limitGb = next) }
            }
        }
        if (all != null) {
            if (albums.isNotEmpty()) item {
                Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.Bottom) {
                    Heading("Albums", Modifier.weight(1f))
                    // To find what is taking up the room.
                    if (albums.size > 1) TextButton({ bySize = !bySize }) {
                        Label(if (bySize) "Largest first" else "By name", size = 14.5.sp, weight = FontWeight.SemiBold, color = Muted)
                    }
                }
            }
            items(listed, key = { "a${it.id}" }) { album ->
                val songs = all.songsOf(album)
                Line(album.name, "${songs(songs.size)}, ${size(songs.sumOf { it.sizeBytes })}", { model.open(Page.OfAlbum(album)) }) { CoverArt(album.coverId) }
            }
        }
    }
}

@Composable
fun OptionsScreen(model: AppModel) {
    val session by model.graph.session.collectAsStateWithLifecycle()
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val used by model.graph.downloads.used.collectAsStateWithLifecycle()
    val crate by model.graph.crate.server.collectAsStateWithLifecycle()
    val diaries by model.graph.diaries.connected.collectAsStateWithLifecycle()
    val update by model.graph.updates.state.collectAsStateWithLifecycle()
    val waiting = update is Updates.State.Ready || update is Updates.State.Fetching || update is Updates.State.Foreign
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding()) {
        item { TopBar("Settings", model::back) }
        if (waiting) item { Update(model.graph.updates) }
        item { Choice(SettingsPart.PLAYING.title, soundState(model).joinToString(", ")) { model.open(Page.OfSettings(SettingsPart.PLAYING)) } }
        item { Choice("Downloads", "${size(used)} on this phone") { model.open(Page.Downloads) } }
        item { Choice(SettingsPart.LOOK.title, "") { model.open(Page.OfSettings(SettingsPart.LOOK)) } }
        item {
            val on = listOfNotNull("Crate server".takeIf { crate != null }) + diaries.keys.map { it.label }
            Choice(SettingsPart.CONNECTIONS.title, on.joinToString(", ")) { model.open(Page.OfSettings(SettingsPart.CONNECTIONS)) }
        }
        item {
            Choice(SettingsPart.ACCOUNT.title, "${session?.userName.orEmpty()} on ${session?.serverName.orEmpty()}") { model.open(Page.OfSettings(SettingsPart.ACCOUNT)) }
        }
        item { Heading("Updates") }
        if (!waiting) item { Update(model.graph.updates) }
        item {
            Toggle("Daily update check", "On GitHub", choices.updates) { on -> model.graph.settings.change { it.copy(updates = on) } }
        }
        item { Label("crate ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", Modifier.padding(16.dp), 14.sp, color = Muted) }
    }
}

@Composable
fun SettingsPartScreen(model: AppModel, part: SettingsPart) = Column(Modifier.fillMaxSize().statusBarsPadding()) {
    TopBar(part.title, model::back)
    when (part) {
        SettingsPart.PLAYING -> Playing(model)
        SettingsPart.LOOK -> Look(model)
        SettingsPart.CONNECTIONS -> Connections(model)
        SettingsPart.ACCOUNT -> Account(model)
    }
}

@Composable
private fun Playing(model: AppModel) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize()) {
        item { Choice("Sound", soundState(model).joinToString(", ").ifEmpty { "Crossfade, equaliser, speed" }) { model.open(Page.Sound) } }
        item {
            Toggle("Autoplay", "Similar songs when the queue ends", choices.goOn) { on ->
                model.graph.settings.change { it.copy(goOn = on) }
            }
        }
        item {
            Toggle(
                "Save mobile data", "MP3 on mobile data. Breaks gapless albums.",
                choices.smallOnMobile,
            ) { on -> model.graph.settings.change { it.copy(smallOnMobile = on) } }
        }
        item {
            Toggle("Shuffle and repeat on the notification", "Also on the lock screen", choices.notificationModes) { on ->
                model.graph.settings.change { it.copy(notificationModes = on) }
            }
        }
        item {
            Toggle("Keep screen on", "While the player is open", choices.screenOn) { on -> model.graph.settings.change { it.copy(screenOn = on) } }
        }
        if (choices.skipped.isNotEmpty()) item { Choice("Left out of shuffle", songs(choices.skipped.size)) { model.open(Page.Skipped) } }
        item { Choice("Gestures", "") { model.open(Page.Gestures) } }
    }
}

@Composable
private fun Look(model: AppModel) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize()) {
        item { Choice("Home screen", "") { model.open(Page.HomeRows) } }
        item {
            Toggle("Open on Library", "", choices.startOnLibrary) { on -> model.graph.settings.change { it.copy(startOnLibrary = on) } }
        }
        item { Toggle("Pure black", "", choices.black) { on -> model.graph.settings.change { it.copy(black = on) } } }
        item { Heading("Highlight colour") }
        item {
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(Tint.entries) { shade ->
                    Chip(shade.label, tint == shade) { model.graph.settings.change { it.copy(accent = shade.name) } }
                }
            }
        }
    }
}

@Composable
private fun Connections(model: AppModel) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val crate by model.graph.crate.server.collectAsStateWithLifecycle()
    val extras by model.graph.crate.extras.collectAsStateWithLifecycle()
    val diaries by model.graph.diaries.connected.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize()) {
        item { Choice("Crate server", if (crate == null) "Not connected" else "Connected") { model.open(Page.Crate) } }
        if (extras.upgrades) item { Choice("FLAC upgrades", "For songs from YouTube") { model.open(Page.Upgrades) } }
        item {
            Choice("Scrobbling", if (diaries.isEmpty()) "ListenBrainz, Last.fm" else diaries.keys.joinToString(" and ") { it.label }) { model.open(Page.Diary) }
        }
        item {
            Toggle("Find missing lyrics", "Sends song and artist names to lrclib.net", choices.findLyrics) { on ->
                model.graph.settings.change { it.copy(findLyrics = on) }
            }
        }
    }
}

@Composable
private fun Account(model: AppModel) {
    val session by model.graph.session.collectAsStateWithLifecycle()
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val sync by model.graph.sync.state.collectAsStateWithLifecycle()
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val accounts by model.graph.accounts.collectAsStateWithLifecycle()
    var leaving by remember { mutableStateOf(false) }
    val unsent = model.graph.store.collectAsStateWithLifecycle().value?.waiting?.collectAsStateWithLifecycle()?.value
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            val about = when {
                sync.running -> "Syncing now"
                sync.problem != null -> model.explain(sync.problem!!)
                unsent?.isEmpty == false -> "Changes waiting to sync"
                else -> "${songs(catalog?.songs?.size ?: 0)}, up to date"
            }
            Choice("Sync now", about) { model.sync(everything = true) }
        }
        if (accounts.size > 1) {
            item { Heading("Servers") }
            items(accounts, key = { "s${it.key}" }) { account ->
                Server(account.session, account.session == session) { model.switchTo(account) }
            }
        }
        item { Choice("Add a server", "", model::addServer) }
        item { Choice("Sign out", "${session?.userName.orEmpty()} on ${session?.serverName.orEmpty()}") { leaving = true } }
        item { Heading("Backup") }
        item {
            val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { it?.let(model::backUp) }
            Choice("Back up", "Settings, lists and history. No passwords.") {
                save.launch("crate-backup.json")
            }
        }
        if (WeeklyBackup.isPossible) item {
            Toggle("Weekly backup", "In Downloads/crate on this phone", choices.weekly) { on ->
                model.graph.settings.change { it.copy(weekly = on) }
                if (on) model.graph.scope.launch { model.graph.weekly.ifDue() }
            }
        }
        item {
            val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(model::restore) }
            Choice("Restore a backup", "Adds to what’s here. Removes nothing.") {
                open.launch(arrayOf("*/*"))
            }
        }
    }
    if (leaving) SignOut(unsent?.isEmpty == false) { yes, erase ->
        leaving = false
        if (yes) model.signOut(erase)
    }
}

/** What a finger does where no button says so. */
@Composable
fun GesturesScreen(model: AppModel) = LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
    item { TopBar("Gestures", model::back) }
    item { Heading("In a list") }
    item { Gesture("Swipe a song right", "Adds it to the queue") }
    item { Gesture("Swipe a song left", "Plays it next") }
    item { Gesture("Hold a song, album or artist", "Opens its menu") }
    item { Heading("In the player") }
    item { Gesture("Swipe the cover sideways", "Next or previous song") }
    item { Gesture("Swipe the cover down", "Closes the player") }
    item { Gesture("Double-tap a side of the cover", "Back or forward 10 seconds") }
    item { Gesture("Tap the song’s length", "Shows the time left") }
    item { Gesture("Tap a line of the lyrics", "Plays from there") }
}

@Composable
private fun Gesture(what: String, does: String) = Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp)) {
    Label(what, weight = FontWeight.SemiBold, lines = 2)
    Label(does, size = 14.sp, color = Muted)
}

/** The last copy of every playlist that is gone. */
@Composable
fun DeletedScreen(model: AppModel) {
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val gone = remember(catalog?.playlists) { model.graph.store.value?.deletedPlaylists().orEmpty() }
    val format = remember { DateFormat.getDateInstance(DateFormat.MEDIUM) }
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { TopBar("Deleted playlists", model::back) }
        if (gone.isEmpty()) item { Message("No deleted playlists") }
        items(gone, key = { it.playlistId }) { copy ->
            Line(copy.name, "${songs(copy.songIds.size)}, ${format.format(Date(copy.at))}", { model.bringBack(copy) }, end = {
                Label("Restore", Modifier.padding(end = 16.dp), 14.5.sp, FontWeight.SemiBold)
            }) { Mosaic(copy.songIds.mapNotNull { catalog?.song(it) }) }
        }
    }
}

@Composable
private fun SignOut(unsent: Boolean, onDone: (Boolean, Boolean) -> Unit) {
    var erase by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { onDone(false, false) },
        containerColor = Raised,
        title = { Label("Sign out?", size = 20.sp, weight = FontWeight.Bold) },
        text = {
            Column {
                val about = if (erase) "Downloads, smart playlists, favourite playlists and history are erased." + if (unsent) " Unsynced changes are lost." else ""
                else "Downloads are removed. Your lists and history come back when you sign in again."
                Label(about, color = Muted, lines = 6)
                Row(
                    Modifier.padding(top = 12.dp).fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(erase, role = Role.Checkbox, onValueChange = { erase = it }).testTag("erase"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(erase, null, colors = CheckboxDefaults.colors(checkedColor = Accent, uncheckedColor = Muted, checkmarkColor = Paper))
                    Label("Also erase lists and history", Modifier.padding(start = 12.dp), 15.sp, lines = 2)
                }
            }
        },
        confirmButton = { TextButton({ onDone(true, erase) }, Modifier.testTag("confirm-yes")) { Label("Sign out", weight = FontWeight.Bold) } },
        dismissButton = { TextButton({ onDone(false, false) }) { Label("Stay signed in") } },
    )
}

@Composable
private fun Update(updates: Updates) {
    val state by updates.state.collectAsStateWithLifecycle()
    when (val now = state) {
        Updates.State.Newest -> Choice("Check for updates", "Build ${BuildConfig.VERSION_CODE}", updates::look)
        Updates.State.Looking -> Choice("Check for updates", "Checking") {}
        is Updates.State.Ready -> Choice("Install build ${now.release.build}", "") { updates.install(now.release) }
        is Updates.State.Fetching -> Choice("Fetching build ${now.release.build}", "${(now.fraction * 100).toInt()} %") {}
        is Updates.State.Foreign -> Choice(
            "Build ${now.release.build} needs a reinstall",
            "Uninstall crate first. Downloads are lost.", updates::openPage,
        )
        is Updates.State.Failed -> Choice("Check for updates", now.why, updates::look)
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
        if (about.isNotEmpty()) Label(about, size = 14.sp, color = Muted, lines = 3)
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
    if (about.isNotEmpty()) Label(about, size = 14.sp, color = Muted, lines = 3)
}
