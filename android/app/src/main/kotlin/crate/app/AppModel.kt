package crate.app

import crate.core.AutoKeep
import crate.core.AlbumFilter
import crate.core.M3u
import android.provider.OpenableColumns
import android.content.Intent
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import crate.core.Shuffle
import kotlinx.coroutines.withTimeoutOrNull
import crate.core.Similar
import crate.core.LibraryStore
import crate.core.PlaylistVersion
import kotlinx.coroutines.withContext
import android.net.Uri
import android.app.Application
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import crate.app.data.PhoneCopy
import crate.app.data.Recent
import crate.app.data.digest
import crate.app.play.GuestService
import crate.app.play.PlayerLink
import crate.app.play.QueueEntry
import crate.core.Album
import crate.core.Catalog
import crate.core.Home
import crate.core.Mix
import crate.core.Smart
import crate.core.Playlist
import crate.core.ServerError
import crate.core.Song
import crate.core.isVideo
import crate.core.mergePlaylist
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class Tab { HOME, SEARCH, LIBRARY }

enum class Wall(val title: String) {
    ADDED("Recently added"), RELEASED("New releases"), HEARTED("Favourite albums"), UNPLAYED("Never played")
}

/** A page opened on top of a tab. */
sealed interface Page {
    data class OfAlbum(val album: Album) : Page
    data class OfPlaylist(val id: String) : Page
    data class OfArtist(val name: String) : Page
    data class OfGenre(val name: String) : Page
    data class OfDecade(val start: Int) : Page
    /** Everything a row on the home page only shows the start of. */
    data class OfWall(val wall: Wall) : Page
    data class AddSongs(val playlistId: String) : Page
    data object Sound : Page
    data object Figures : Page
    data object Skipped : Page
    data object HomeRows : Page
    data class OfMix(val mix: Mix) : Page
    /** A playlist made of rules. */
    data class OfSmart(val id: String) : Page
    /** Its rules, being written. Null starts a new one. */
    data class Rules(val id: String?) : Page
    data object Downloads : Page
    /** What was listened to on this phone. */
    data object History : Page
    data object Options : Page
    data class OfSettings(val part: SettingsPart) : Page
    data object Gestures : Page
    /** The code guests scan to add songs to the queue. */
    data object Guests : Page
    data object Deleted : Page
    data object Crate : Page
    data object Diary : Page
    data object Upgrades : Page
    data object AddServer : Page
}

enum class Shelf(val label: String) {
    PLAYLISTS("Playlists"), ALBUMS("Albums"), ARTISTS("Artists"), SONGS("Songs"), GENRES("Genres"), DECADES("Decades")
}

/** The pages that the settings are divided into. */
enum class SettingsPart(val title: String) {
    PLAYING("Playing and sound"), LOOK("Look"), CONNECTIONS("Connections"), ACCOUNT("Account and backup")
}


/** The song a menu is open for, and the playlist it was opened in. */
data class SongMenu(val song: Song, val playlistId: String? = null, val index: Int = -1)

/** Several songs that go by one name, such as an album, with its menu open. */
data class Batch(
    val name: String,
    val songs: List<Song>,
    val coverId: String? = songs.firstNotNullOfOrNull { it.coverId },
    /** Picked one by one. The picking ends once something was done with them. */
    val picked: Boolean = false,
    /** Opened from the album's own page, which already has buttons for half of it. */
    val onPage: Boolean = false,
)

/** A short message at the bottom, with a way back when there is one. */
data class Note(val text: String, val undo: (() -> Unit)? = null)

@OptIn(ExperimentalCoroutinesApi::class)
class AppModel(private val app: Application) : AndroidViewModel(app) {
    val graph = app.graph
    val player = PlayerLink(app)

    val catalog: StateFlow<Catalog?> = graph.store.flatMapLatest { it?.catalog ?: flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // --- Where the person is ---

    var tab by mutableStateOf(if (graph.settings.choices.value.startOnLibrary) Tab.LIBRARY else Tab.HOME)
    val pages = mutableStateListOf<Page>()
    var playerOpen by mutableStateOf(false)
    var queueOpen by mutableStateOf(false)
    var lyricsOpen by mutableStateOf(false)
    var soundOpen by mutableStateOf(false)
    var menu by mutableStateOf<SongMenu?>(null)

    var batch by mutableStateOf<Batch?>(null)

    /** Songs being picked one by one, in the order they were picked. While there are any, a tap picks or drops a song. */
    var selected by mutableStateOf(emptyList<Song>())

    fun select(song: Song) {
        selected = if (selected.any { it.id == song.id }) selected.filterNot { it.id == song.id } else selected + song
    }

    /** Songs waiting for a playlist to be picked. */
    var adding by mutableStateOf<List<Song>?>(null)

    var shelf by mutableStateOf(Shelf.PLAYLISTS)
    /** The song whose details are on screen. */
    var details by mutableStateOf<Song?>(null)

    /** Whether the choice of orders is on screen. */
    var ordering by mutableStateOf(false)
    /** Whether the library's own menu is on screen. */
    var libraryMenu by mutableStateOf(false)
    var onlyOnPhone by mutableStateOf(false)
    /** Which albums the library shows, until the app is closed. */
    var albumFilter by mutableStateOf<AlbumFilter>(AlbumFilter.All)
    var typed by mutableStateOf("")

    var note by mutableStateOf<Note?>(null)
        private set
    private var noteTimer: Job? = null

    /** The menu for an album that is not open, from a long press on its cover. */
    fun albumMenu(album: Album) {
        val songs = catalog.value?.songsOf(album).orEmpty()
        if (songs.isNotEmpty()) batch = Batch(album.name, songs, album.coverId)
    }

    /** The same for an artist, a genre or a decade: everything on these albums. */
    fun albumsMenu(name: String, albums: List<Album>) {
        val library = catalog.value ?: return
        val songs = albums.flatMap { library.songsOf(it) }
        if (songs.isNotEmpty()) batch = Batch(name, songs)
    }

    /** Takes a song off the queue, with a way back: the button sits right under a thumb. */
    fun unqueue(entry: QueueEntry) {
        val at = player.queue.value.upcoming.indexOfFirst { it.entry == entry.entry }
        if (at < 0) return
        player.remove(entry)
        say("Removed ${entry.song.title}") { player.putBack(entry, at) }
    }

    fun shuffleQueue() {
        val before = player.queue.value.upcoming
        if (before.size < 2) return
        // What was added by hand stays ahead of the rest, each mixed among its own.
        val (added, rest) = before.partition { it.added }
        player.reorder(added.shuffled() + rest.shuffled())
        say("Shuffled what’s next") { player.reorder(before) }
    }

    fun clearQueue() {
        val upcoming = player.queue.value.upcoming
        if (upcoming.isEmpty()) return
        player.clearUpcoming()
        say("Queue cleared") { player.putBack(upcoming) }
    }

    fun playNext(song: Song) {
        player.playNext(listOf(song))
        say("Plays next")
    }

    fun queue(song: Song) {
        player.addToQueue(listOf(song))
        say("Added to the queue")
    }

    fun say(text: String, undo: (() -> Unit)? = null) {
        note = Note(text, undo)
        noteTimer?.cancel()
        noteTimer = viewModelScope.launch {
            delay(if (undo == null) 3_000 else 7_000)
            note = null
        }
    }

    fun undo() {
        note?.undo?.invoke()
        note = null
    }

    /** Keeps what was typed in search, for the next time. Only the latest few. */
    fun rememberSearch() {
        val typed = typed.trim()
        if (typed.length < 2) return
        graph.settings.change { all ->
            all.copy(searches = (listOf(typed) + all.searches.filterNot { it.equals(typed, ignoreCase = true) }).take(8))
        }
    }

    /** Something was picked while the search results were on screen. */
    private fun pickedInSearch() {
        if (tab == Tab.SEARCH && pages.isEmpty() && !playerOpen) rememberSearch()
    }

    fun open(page: Page) {
        pickedInSearch()
        closePlayer()
        menu = null
        if (pages.lastOrNull() != page) pages += page
    }

    fun go(to: Tab) {
        pages.clear()
        tab = to
    }

    private fun closePlayer() {
        playerOpen = false
        queueOpen = false
        lyricsOpen = false
        soundOpen = false
    }

    /** False when there is nothing left to go back from. */
    val canGoBack get() = playerOpen || pages.isNotEmpty() || tab != Tab.HOME

    fun back() {
        when {
            soundOpen -> soundOpen = false
            lyricsOpen -> lyricsOpen = false
            queueOpen -> queueOpen = false
            playerOpen -> playerOpen = false
            pages.isNotEmpty() -> pages.removeAt(pages.lastIndex)
            else -> tab = Tab.HOME
        }
    }

    // --- Signing in and out ---

    var signingIn by mutableStateOf(false)
        private set
    var signInProblem by mutableStateOf<String?>(null)
        private set

    fun signIn(address: String, name: String, password: String) {
        if (signingIn) return
        signingIn = true
        signInProblem = null
        viewModelScope.launch {
            try {
                graph.signedIn(graph.connector.signIn(address, name, password, deviceId(address, name)))
                arrive()
            } catch (e: ServerError) {
                signInProblem = explain(e)
            } finally {
                signingIn = false
            }
        }
    }

    /** Another library is on screen now. Its queue comes back by itself, paused. */
    private fun arrive() {
        closePlayer()
        menu = null
        adding = null
        // Songs and albums of the other library.
        selected = emptyList()
        batch = null
        details = null
        albumFilter = AlbumFilter.All
        note = null
        pages.clear()
        tab = Tab.HOME
        typed = ""
        onlyOnPhone = false
        signInProblem = null
        if (graph.session.value == null) return
        graph.sync.sync()
        graph.downloads.applySettings()
        refreshCrate()
    }

    fun switchTo(account: Graph.Account) {
        graph.switchTo(account.key)
        arrive()
    }

    /** Opens the form for another server. */
    fun addServer() {
        signInProblem = null
        open(Page.AddServer)
    }

    fun signOut(erase: Boolean = false) {
        graph.signOut(erase)
        arrive()
    }

    // --- Playing ---

    fun playAlbum(album: Album, songs: List<Song>, at: Int = 0, shuffle: Boolean = false) {
        graph.settings.played(Recent(Recent.Kind.ALBUM, album.id))
        if (shuffle) player.shuffled(songs, album.name) else player.play(songs, at, album.name)
    }

    /** The song, then others from the library that go with it. */
    fun moreLike(song: Song) {
        viewModelScope.launch {
            val library = catalog.value ?: return@launch
            val offline = graph.sync.state.value.noServer
            val suggested = if (offline) emptyList() else suggestions(song.id)
            val copies = graph.downloads.copies.value
            val more = withContext(Dispatchers.Default) {
                Similar.pick(library, listOf(song), suggested, 40, graph.settings.choices.value.skipped) { !offline || copies.has(it) }
            }
            val from = "Like ${song.title}"
            if (more.isEmpty()) say("No similar songs")
            else if (player.now.value?.song?.id == song.id) {
                player.follow(more, from)
                say("Similar songs queued next")
            } else player.play(listOf(song) + more, 0, from)
        }
    }

    /** The whole library, or what is liked in it, shuffled. Asked for from the app's icon. */
    fun shuffleEverything(favourites: Boolean) {
        if (graph.session.value == null) return
        viewModelScope.launch {
            // The app may only just have started.
            val library = withTimeoutOrNull(15_000) { catalog.first { it != null } } ?: return@launch
            val copies = graph.downloads.copies.value
            val offline = graph.sync.state.value.noServer
            val songs = library.songs.filter { (!favourites || it.favourite) && (!offline || copies.has(it)) }
            if (songs.isEmpty()) say(if (favourites) "No favourites yet" else "No songs yet")
            else player.shuffled(songs, if (favourites) "Favourite songs" else "Everything")
        }
    }

    /** One album, picked by chance, from its first song. */
    fun playRandomAlbum() {
        if (graph.session.value == null) return
        viewModelScope.launch {
            val library = withTimeoutOrNull(15_000) { catalog.first { it != null } } ?: return@launch
            val copies = graph.downloads.copies.value
            val offline = graph.sync.state.value.noServer
            val songs = library.songs.filter { !offline || copies.has(it) }.groupBy { it.albumId }.values.randomOrNull()
            if (songs == null) say("No songs yet")
            else player.play(songs.sortedWith(compareBy({ it.disc }, { it.track })), 0, songs.first().album)
        }
    }

    /** Puts an album or playlist on the phone's home screen. */
    fun pin(kind: Recent.Kind, id: String, name: String, coverId: String?) {
        viewModelScope.launch {
            if (!Pins.add(app, kind, id, name, coverId)) say("Your home screen doesn’t allow it")
        }
    }

    /** Plays what was tapped on the phone's home screen. If that is what played last, it goes on where it stopped. */
    fun playPinned(kind: String, id: String) {
        if (graph.session.value == null) return
        viewModelScope.launch {
            val library = withTimeoutOrNull(15_000) { catalog.first { it != null } } ?: return@launch
            val album = if (kind == Recent.Kind.ALBUM.name) library.album(id) else null
            val list = if (kind == Recent.Kind.PLAYLIST.name) library.playlists.firstOrNull { it.id == graph.store.value?.settled(id) } else null
            val songs = album?.let { library.songsOf(it) } ?: list?.let { library.songsOf(it) } ?: return@launch say("Not in your library any more")
            val name = album?.name ?: list!!.name
            // The queue of last time takes a moment to come back.
            val last = withTimeoutOrNull(1_500) { player.now.first { it != null } }?.entry
            when {
                songs.isEmpty() -> say("No songs in $name")
                last?.from == name && songs.any { it.id == last.song.id } -> player.resume()
                album != null -> playAlbum(album, songs)
                else -> playPlaylist(list!!, songs)
            }
        }
    }

    fun sharePlaylist(name: String, songs: List<Song>) =
        shareText(name + "\n\n" + songs.mapIndexed { i, song -> "${i + 1}. ${song.artist} - ${song.title}" }.joinToString("\n"))

    /** Sends words to another app. */
    fun shareText(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        app.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Whole albums in a random order, each from its first track. */
    fun shuffleAlbums(library: Catalog) {
        val copies = graph.downloads.copies.value
        val only = onlyOnPhone
        viewModelScope.launch {
            val songs = withContext(Dispatchers.Default) {
                Shuffle.albums(library, graph.settings.choices.value.skipped) { !only || copies.has(it) }
            }
            if (songs.isEmpty()) say("No albums")
            else player.play(songs, 0, "Albums, shuffled")
        }
    }

    /**
     * What the server thinks goes with a song, if it says so quickly. The request is waited for, not run, here:
     * a read from the network can't be stopped, so running it here would wait as long as the server takes.
     */
    private suspend fun suggestions(songId: String): List<String> {
        val server = graph.server ?: return emptyList()
        val asked = graph.scope.async(Dispatchers.IO) {
            try {
                server.similar(songId, 60)
            } catch (e: ServerError) {
                emptyList()
            }
        }
        return withTimeoutOrNull(8_000) { asked.await() }.orEmpty()
    }

    /** Songs that go with these, none of them among them. For an artist that is others who sound alike. */
    fun moreLikeThese(name: String, songs: List<Song>) {
        viewModelScope.launch {
            val library = catalog.value ?: return@launch
            val seed = songs.filter { !it.isVideo }.randomOrNull() ?: return@launch
            val offline = graph.sync.state.value.noServer
            val suggested = if (offline) emptyList() else suggestions(seed.id)
            val copies = graph.downloads.copies.value
            val more = withContext(Dispatchers.Default) {
                // The last of what was heard counts most, so these are mixed up first.
                Similar.pick(library, songs.shuffled(), suggested, 40, graph.settings.choices.value.skipped) { !offline || copies.has(it) }
            }
            if (more.isEmpty()) say("No similar songs")
            else player.play(more, 0, "Like $name")
        }
    }

    fun playPlaylist(list: Playlist, songs: List<Song>, at: Int = 0, shuffle: Boolean = false) {
        graph.settings.played(Recent(Recent.Kind.PLAYLIST, list.id))
        if (shuffle) player.shuffled(songs, list.name) else player.play(songs, at, list.name)
    }

    fun play(song: Song) {
        if (song.isVideo && cannotCastVideos()) return
        pickedInSearch()
        player.play(listOf(song), 0, song.album)
    }

    /** The results from YouTube play on from the one that was picked, and can be shuffled. */
    fun playVideos(found: List<Song>, at: Int) {
        if (cannotCastVideos()) return
        pickedInSearch()
        player.play(found, at, "YouTube")
    }

    private fun cannotCastVideos(): Boolean {
        if (player.now.value?.casting != true || graph.crate.extras.value.speakersPlayVideos) return false
        say("Update your server to cast YouTube songs")
        return true
    }

    fun shuffle() = player.shuffle()

    // --- Changing things. Every change shows at once and is sent when the server can be reached. ---

    fun love(list: Playlist) = graph.settings.change {
        val id = graph.store.value?.settled(list.id) ?: list.id
        val on = isLoved(list, it.loved)
        // It may have been loved under the name it had before the server knew it.
        it.copy(loved = if (on) it.loved.filterTo(mutableSetOf()) { old -> graph.store.value?.settled(old) != id } else it.loved + id)
    }

    fun isLoved(list: Playlist, loved: Set<String>) = list.id in loved || loved.any { graph.store.value?.settled(it) == list.id }

    /** What the first page shows, worked out again when the library or the connection changes. */
    val home: StateFlow<Home?> = combine(catalog, graph.sync.state.map { it.noServer }.distinctUntilChanged(), graph.downloads.copies) { all, offline, copies ->
        Triple(all, offline, if (offline) copies.filterValues { it.state == PhoneCopy.State.DONE }.keys else emptySet())
    }.distinctUntilChanged().mapLatest { (all, offline, here) ->
        all?.let { Home.of(it, System.currentTimeMillis()) { song -> !offline || song.id in here } }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun favourite(song: Song) {
        val now = catalog.value?.song(song.id)?.favourite ?: song.favourite
        graph.store.value?.setFavourite(song.id, !now)
        graph.sync.soon()
        if (!now) graph.downloads.keepUp()
    }

    fun favouriteArtist(name: String) {
        val library = catalog.value ?: return
        val album = library.artists.firstOrNull { it.name.equals(name, ignoreCase = true) }?.albums?.firstOrNull() ?: return
        graph.store.value?.setArtistFavourite(name, album.id, name.lowercase() !in library.favouriteArtists)
        graph.sync.soon()
    }

    fun favouriteAlbum(id: String) {
        val album = catalog.value?.album(id) ?: return
        graph.store.value?.setAlbumFavourite(id, !album.favourite)
        graph.sync.soon()
        if (!album.favourite) graph.downloads.keepUp()
    }

    /** A playlist of the same songs, in the same order, under a new name. */
    fun copy(list: Playlist) {
        graph.store.value?.createPlaylist("${list.name} copy", list.songIds) ?: return
        graph.sync.soon()
        say("Made ${list.name} copy")
    }

    /** Writes down the rules and leaves the page of the playlist they make on screen. */
    fun save(rules: Smart) {
        graph.settings.change { all ->
            val at = all.smart.indexOfFirst { it.id == rules.id }
            all.copy(smart = if (at < 0) all.smart + rules else all.smart.map { if (it.id == rules.id) rules else it })
        }
        back()
        if (pages.lastOrNull() != Page.OfSmart(rules.id)) open(Page.OfSmart(rules.id))
    }

    fun delete(rules: Smart) {
        val at = graph.settings.choices.value.smart.indexOfFirst { it.id == rules.id }
        if (at < 0) return
        graph.settings.change { all -> all.copy(smart = all.smart.filterNot { it.id == rules.id }) }
        pages.removeAll { it == Page.Rules(rules.id) || it == Page.OfSmart(rules.id) }
        val account = graph.settings.choices.value.account
        say("Deleted ${rules.name}") {
            // It goes back where it was, unless someone else has signed in since.
            graph.settings.change { all ->
                if (all.account != account) all else all.copy(smart = all.smart.toMutableList().apply { add(at.coerceAtMost(size), rules) })
            }
        }
    }

    /** Writes the playlist into the file that was picked. */
    fun export(songs: List<Song>, to: Uri) {
        viewModelScope.launch {
            val done = withContext(Dispatchers.IO) {
                runCatching { app.contentResolver.openOutputStream(to, "wt")!!.use { it.write(M3u.write(songs).toByteArray()) } }.isSuccess
            }
            say(if (done) "Exported" else "Export failed")
        }
    }

    /** Makes a playlist of the library's songs that an M3U file lists, named after the file. */
    fun importPlaylist(from: Uri) {
        val library = catalog.value?.songs ?: return
        viewModelScope.launch {
            val read = withContext(Dispatchers.IO) {
                runCatching {
                    val name = app.contentResolver.query(from, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                    val bytes = app.contentResolver.openInputStream(from)!!.use { it.readNBytesCompat(MOST_M3U) }
                    (name?.substringBeforeLast('.') ?: "Imported") to M3u.match(M3u.read(M3u.text(bytes)), library)
                }.getOrNull()
            }
            val (name, found) = read ?: return@launch say("Import failed")
            if (found.songs.isEmpty()) return@launch say("No songs from that file are in your library")
            graph.store.value?.createPlaylist(name, found.songs.map { it.id }) ?: return@launch
            graph.sync.soon()
            say("Added $name" + if (found.missing > 0) ", ${found.missing} not found" else "")
        }
    }

    /** Only the lines that repeat a song go: each stays where it came first. */
    fun removeDuplicates(list: Playlist) = edit(list, "Duplicates removed") { it.distinct() }

    /** Sends the song's name to another app. */
    fun share(song: Song) = shareText("${song.artist} - ${song.title}")

    fun download(songs: List<Song>) {
        graph.downloads.download(songs)
        say(if (graph.downloads.full.value) "That doesn’t fit in your download limit" else "Downloading")
    }

    /** Writes the backup into the file that was picked. */
    fun backUp(to: Uri) {
        viewModelScope.launch {
            val done = withContext(Dispatchers.IO) {
                runCatching { app.contentResolver.openOutputStream(to, "wt")!!.use { it.write(graph.settings.backup().toByteArray()) } }.isSuccess
            }
            say(if (done) "Backed up" else "Backup failed")
        }
    }

    fun restore(from: Uri) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                // Years of history take a few megabytes. Whatever is much larger is something else.
                runCatching { app.contentResolver.openInputStream(from)!!.use { it.readNBytesUpTo(50_000_000) } }.getOrNull()
            }
            if (!withContext(Dispatchers.Default) { graph.settings.restore(text.orEmpty()) }) return@launch say("Not a backup file")
            restored()
        }
    }

    fun restoreText(text: String) {
        if (graph.settings.restore(text)) restored() else say("Not a backup file")
    }

    private fun restored() {
        graph.downloads.applySettings()
        graph.sync.soon()
        say("Restored")
    }

    fun createPlaylist(name: String, songs: List<Song>) {
        if (name.isBlank()) return
        val (videos, own) = songs.partition { it.isVideo }
        val id = graph.store.value?.createPlaylist(name, own.map { it.id }) ?: return
        graph.sync.soon()
        videos.forEach { graph.crate.keep(it, id) }
        say(if (songs.isEmpty()) "Made $name" else if (videos.isEmpty()) "Added to $name" else ON_THE_WAY)
    }

    /** The songs stay where they are, and a copy of the list is kept for 30 days. */
    fun delete(list: Playlist) {
        val store = graph.store.value ?: return
        val id = store.settled(list.id)
        store.deletePlaylist(id)
        pages.removeAll { it == Page.OfPlaylist(list.id) || it == Page.OfPlaylist(id) || it == Page.AddSongs(id) }
        // The server hears of it once there is no changing your mind.
        graph.scope.launch {
            delay(LibraryStore.UNDO_TIME)
            graph.sync.soon()
        }
        say("Deleted ${list.name}") { store.deletedPlaylists().firstOrNull { it.playlistId == id }?.let(::bringBack) }
    }

    fun bringBack(copy: PlaylistVersion) {
        graph.store.value?.restorePlaylist(copy)
        graph.sync.soon()
        say("${copy.name} is back")
    }

    fun rename(list: Playlist, name: String) {
        if (name.isBlank() || name.trim() == list.name) return
        graph.store.value?.renamePlaylist(list.id, name)
        graph.sync.soon()
    }

    fun addTo(list: Playlist, songs: List<Song>) {
        val (videos, own) = songs.partition { it.isVideo }
        if (own.isNotEmpty()) edit(list, "Added to ${list.name}") { ids -> ids + own.map { it.id } }
        videos.forEach { graph.crate.keep(it, list.id) }
        if (videos.isNotEmpty()) say(ON_THE_WAY)
    }

    /** Puts a song from YouTube in the library. */
    fun keepVideo(song: Song, download: Boolean = false) {
        graph.crate.keep(song, download = download)
        say(ON_THE_WAY)
    }

    // --- The optional crate server ---

    var crateAddress by mutableStateOf("")
    var crateCode by mutableStateOf("")

    /** Shows the field for a code. Without one, the account on the music server is enough. */
    var crateByCode by mutableStateOf(false)
    var connecting by mutableStateOf(false)
        private set
    var crateProblem by mutableStateOf<String?>(null)
        private set

    /** Fills in the form from a scanned code. */
    fun offerCrate(address: String, code: String) {
        crateAddress = address.take(300)
        crateCode = code.take(40)
        crateByCode = crateCode.isNotBlank()
        crateProblem = null
        if (graph.session.value != null) open(Page.Crate)
    }

    fun connectCrate() {
        if (connecting) return
        connecting = true
        crateProblem = null
        viewModelScope.launch {
            try {
                graph.crate.connect(crateAddress, if (crateByCode) crateCode else "")
                crateAddress = ""
                crateCode = ""
                crateByCode = false
                say("Connected")
            } catch (e: ServerError) {
                crateProblem = when (e) {
                    is ServerError.Unreachable -> "Can’t reach that address"
                    is ServerError.LoginPageInFront ->
                        "A login page is in the way. It must allow /app/api/."
                    else -> explain(e)
                }
            } finally {
                connecting = false
            }
        }
    }

    var openingGuests by mutableStateOf(false)
        private set

    fun startGuests() {
        if (openingGuests) return
        openingGuests = true
        viewModelScope.launch {
            try {
                graph.guests.start()
                if (graph.guests.open.value != null) GuestService.start(app)
            } catch (e: ServerError) {
                say(explain(e))
            } finally {
                openingGuests = false
            }
        }
    }

    fun refreshCrate() {
        viewModelScope.launch { graph.crate.refresh() }
    }

    init {
        graph.scope.launch { graph.weekly.ifDue() }
        viewModelScope.launch { graph.crate.news.collect { say(it) } }
        viewModelScope.launch { graph.news.collect { say(it) } }
        viewModelScope.launch {
            graph.store.flatMapLatest { it?.unsaved ?: flowOf(false) }.collect { if (it) say("Phone storage is full") }
        }
    }

    fun removeFrom(listId: String, index: Int, songId: String) {
        val list = catalog.value?.playlists?.firstOrNull { it.id == graph.store.value?.settled(listId) } ?: return
        edit(list, "Removed from ${list.name}") { ids ->
            // The list can have changed since the menu was opened.
            val at = if (ids.getOrNull(index) == songId) index else ids.indexOf(songId)
            if (at < 0) ids else ids.filterIndexed { i, _ -> i != at }
        }
    }

    /** The playlist can have changed while it was being edited, so only what was done to it counts. */
    fun reorder(list: Playlist, from: List<String>, to: List<String>) =
        edit(list, "New order saved") { now -> mergePlaylist(from, to, now).songIds }

    fun restore(list: Playlist, ids: List<String>) = edit(list, "Earlier version restored") { ids }

    private fun edit(list: Playlist, said: String, how: (List<String>) -> List<String>) {
        val store = graph.store.value ?: return
        val before = catalog.value?.playlists?.firstOrNull { it.id == store.settled(list.id) }?.songIds ?: list.songIds
        store.editPlaylist(list.id, how)
        val after = how(before)
        graph.sync.soon()
        say(said) {
            store.changePlaylist(list.id, after, before)
            graph.sync.soon()
        }
    }

    fun keep(list: Playlist, keep: Boolean) {
        graph.settings.change { it.copy(kept = if (keep) it.kept + list.id else it.kept - list.id) }
        if (keep) graph.downloads.keepUp()
    }

    /** Switches one of the [AutoKeep] sets. Switching it off leaves what is on the phone. */
    fun keepSet(set: String, keep: Boolean) {
        graph.settings.change { it.copy(kept = if (keep) it.kept + set else it.kept - set) }
        if (keep) graph.downloads.keepUp()
    }

    /** Removes copies from this phone, except songs another kept playlist still needs. */
    fun removeCopies(songs: List<Song>, of: Playlist? = null) {
        if (of != null) keep(of, false)
        val catalog = catalog.value ?: return
        val kept = graph.settings.choices.value.kept
        val needed = catalog.playlists.filter { it.id in kept }.flatMapTo(mutableSetOf()) { it.songIds }
        AutoKeep.songs(catalog, kept).forEach { needed += it.id }
        val removable = songs.filter { it.id !in needed }
        graph.downloads.remove(removable)
        if (removable.size < songs.size) say("Kept ${songs.size - removable.size} for auto-download")
    }

    fun sync(everything: Boolean = false) {
        if (graph.session.value != null) graph.sync.sync(everything)
    }

    fun explain(problem: Throwable): String = when (problem) {
        is ServerError.BadAddress -> "Invalid address"
        is ServerError.Unreachable -> "Can’t reach your server"
        is ServerError.NotSecure ->
            "No https. On a trusted network, start the address with http://"
        is ServerError.NotAMusicServer -> "No music server at that address"
        is ServerError.LoginPageInFront ->
            "A login page is in the way. Use an address that skips it."
        is ServerError.WrongLogin -> "Wrong name or password"
        else -> problem.message ?: "Something went wrong."
    }

    // Different for every app and reset with the phone, so it says nothing about the person. Different for
    // every account too: Jellyfin can end the first person's sign-in when a second one uses the same device.
    private fun deviceId(address: String, name: String): String {
        val id = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        return digest("crate$id ${address.trim().lowercase()} ${name.trim().lowercase()}")
    }

    override fun onCleared() = player.release()
}

private const val ON_THE_WAY = "Adding to your library"

/** The songs of this list that are on the phone. */
fun Map<String, PhoneCopy>.has(song: Song) = this[song.id]?.state == PhoneCopy.State.DONE

/** Up to [most] bytes as text. The stream's own way of doing this needs Android 13. */
private fun java.io.InputStream.readNBytesUpTo(most: Int): String {
    val out = java.io.ByteArrayOutputStream()
    val some = ByteArray(8_192)
    while (out.size() < most) {
        val read = read(some)
        if (read < 0) break
        out.write(some, 0, read)
    }
    return out.toString("UTF-8")
}

private const val MOST_M3U = 4_000_000

/** InputStream.readNBytes is newer than Android 8. */
private fun java.io.InputStream.readNBytesCompat(most: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (out.size() < most) {
        val n = read(buffer, 0, minOf(buffer.size, most - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}
