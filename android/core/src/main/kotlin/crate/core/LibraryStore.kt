package crate.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** A change to a playlist that the server has not confirmed yet. */
@Serializable
data class PlaylistEdit(
    /** The server's songs when the change was made. */
    val base: List<String> = emptyList(),
    /** The songs as they should be. Null when only the name changed. */
    val songs: List<String>? = null,
    val name: String? = null,
    /** True for a playlist the server has never seen. */
    val isNew: Boolean = false,
)

/** A write that is watched for a while, because a busy Jellyfin can quietly undo it. */
@Serializable
data class Written(val before: List<String>, val after: List<String>, val at: Long, val tries: Int = 1)

@Serializable
data class Play(val songId: String, val at: Long)

@Serializable
data class ArtistHeart(val name: String, val albumId: String, val favourite: Boolean)

/** Everything done on the phone that still has to reach the server. */
@Serializable
data class Outbox(
    val edits: Map<String, PlaylistEdit> = emptyMap(),
    val written: Map<String, Written> = emptyMap(),
    val favourites: Map<String, Boolean> = emptyMap(),
    val plays: List<Play> = emptyList(),
    val albumFavourites: Map<String, Boolean> = emptyMap(),
    /** By the artist's name in lower case. */
    val artistFavourites: Map<String, ArtistHeart> = emptyMap(),
    /** Playlist writes that were started and not seen to arrive. What is on the server may be half of one. */
    val sending: Map<String, Written> = emptyMap(),
    /** True once every playlist was copied to the earlier versions, before crate began to change them in small steps. */
    val copied: Boolean = false,
    /** Playlists to delete, with the time that was asked for. */
    val deleted: Map<String, Long> = emptyMap(),
    /** The server's ids for playlists that were made on the phone. Settings and screens may still know the first one. */
    val arrived: Map<String, String> = emptyMap(),
) {
    val isEmpty get() = edits.isEmpty() && deleted.isEmpty() && favourites.isEmpty() && albumFavourites.isEmpty() && artistFavourites.isEmpty() && plays.isEmpty()
}

/** How a playlist looked before a change replaced it. */
@Serializable
data class PlaylistVersion(val playlistId: String, val name: String, val songIds: List<String>, val at: Long)

/**
 * The library on the phone, and its sync with the server.
 *
 * Changes show at once and wait in the [Outbox], which survives a restart. They
 * are sent when the server can be reached, merged with whatever changed there.
 */
class LibraryStore(private val folder: File, private val now: () -> Long = System::currentTimeMillis) {
    private val syncing = Mutex()
    private val lock = Any()
    private val savingLibrary = Any()
    private val savingChanges = Any()

    private var known = Catalog() // as the server last had it
    private var outbox = Outbox()
    private var versions = emptyList<PlaylistVersion>()

    private val _catalog = MutableStateFlow<Catalog?>(null)

    /** The library with the phone's own changes in it. Null until something is known. */
    val catalog: StateFlow<Catalog?> = _catalog.asStateFlow()

    private val _unsaved = MutableStateFlow(false)

    /** True while the last write failed, most likely for lack of room. What was changed is still held in memory. */
    val unsaved: StateFlow<Boolean> = _unsaved.asStateFlow()

    private val _waiting = MutableStateFlow(Outbox())
    val waiting: StateFlow<Outbox> = _waiting.asStateFlow()

    suspend fun open() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (_catalog.value != null) return@withContext
            outbox = read(OUTBOX, Outbox.serializer()) ?: Outbox()
            versions = read(VERSIONS, ListSerializer(PlaylistVersion.serializer())).orEmpty()
            read(CATALOG, Catalog.serializer())?.shared()?.let { known = it; saved = it }
            if (known.albums.isNotEmpty() || known.playlists.isNotEmpty() || outbox.edits.isNotEmpty()) show()
        }
    }

    // --- Changes made on the phone ---

    fun createPlaylist(name: String, songIds: List<String> = emptyList()): String {
        val id = NEW + UUID.randomUUID()
        change { it.copy(edits = it.edits + (id to PlaylistEdit(songs = songIds, name = name.trim(), isNew = true))) }
        return id
    }

    fun renamePlaylist(id: String, name: String) = edit(id) { it.copy(name = name.trim()) }

    fun editPlaylist(id: String, how: (List<String>) -> List<String>) {
        val current = _catalog.value?.playlists?.firstOrNull { it.id == settled(id) } ?: return
        val next = how(current.songIds)
        if (next != current.songIds) edit(id) { it.copy(songs = next) }
    }

    /** Turns [from] into [to], and keeps what was added to the playlist or taken off it since someone saw [from]. */
    fun changePlaylist(id: String, from: List<String>, to: List<String>) =
        editPlaylist(id) { now -> mergePlaylist(from, to, now).songIds }

    private fun edit(id: String, how: (PlaylistEdit) -> PlaylistEdit) = change { box ->
        val key = settled(id)
        val base = known.playlists.firstOrNull { it.id == key }?.songIds.orEmpty()
        box.copy(edits = box.edits + (key to how(box.edits[key] ?: PlaylistEdit(base = base))))
    }

    /** Takes a playlist away. The songs stay, and so does a copy of the list: see [deletedPlaylists]. */
    fun deletePlaylist(id: String) {
        val key = settled(id)
        val list = _catalog.value?.playlists?.firstOrNull { it.id == key } ?: return
        remember(listOf(list))
        change { box ->
            val rest = box.copy(edits = box.edits - key, sending = box.sending - key, written = box.written - key)
            if (box.edits[key]?.isNew == true) rest else rest.copy(deleted = box.deleted + (key to now()))
        }
    }

    /** Brings back a deleted playlist as it was. When it has already left the server, it is made there again. */
    fun restorePlaylist(copy: PlaylistVersion) {
        val waiting = synchronized(lock) { copy.playlistId in outbox.deleted && known.playlists.any { it.id == copy.playlistId } }
        if (waiting) {
            change { it.copy(deleted = it.deleted - copy.playlistId) }
            editPlaylist(copy.playlistId) { copy.songIds }
            if (_catalog.value?.playlists?.firstOrNull { it.id == copy.playlistId }?.name != copy.name) renamePlaylist(copy.playlistId, copy.name)
        } else renumber(copy.playlistId, createPlaylist(copy.name, copy.songIds))
    }

    /** The last copy of every playlist that is gone, the latest first. Kept for 30 days. */
    fun deletedPlaylists(): List<PlaylistVersion> = synchronized(lock) {
        val here = _catalog.value?.playlists.orEmpty().mapTo(mutableSetOf()) { it.id }
        versions.filter { it.playlistId !in here && it.songIds.isNotEmpty() && now() - it.at < KEEP_VERSIONS }
            .groupBy { it.playlistId }.values.map { all -> all.asReversed().maxBy { it.at } }.sortedByDescending { it.at }
    }

    /** Earlier versions follow a playlist to its new id. */
    private fun renumber(from: String, to: String) {
        if (synchronized(lock) { versions.none { it.playlistId == from } }) return
        synchronized(lock) { versions = versions.map { if (it.playlistId == from) it.copy(playlistId = to) else it } }
        write(VERSIONS, ListSerializer(PlaylistVersion.serializer())) { versions }
    }

    fun setFavourite(songId: String, favourite: Boolean) = change { it.copy(favourites = it.favourites + (songId to favourite)) }

    fun setAlbumFavourite(albumId: String, favourite: Boolean) =
        change { it.copy(albumFavourites = it.albumFavourites + (albumId to favourite)) }

    fun setArtistFavourite(name: String, albumId: String, favourite: Boolean) =
        change { it.copy(artistFavourites = it.artistFavourites + (name.lowercase() to ArtistHeart(name, albumId, favourite))) }

    fun addPlay(songId: String) = change { it.copy(plays = (it.plays + Play(songId, now())).takeLast(MAX_PLAYS)) }

    /** Newest first, from the last 30 days. */
    fun versionsOf(playlistId: String): List<PlaylistVersion> =
        synchronized(lock) { versions.filter { it.playlistId == settled(playlistId) }.asReversed().sortedByDescending { it.at } }

    /** The server's id for a playlist that was made on the phone, once it has one. */
    fun settled(id: String): String = synchronized(lock) { outbox.arrived[id] ?: id }

    private fun change(how: (Outbox) -> Outbox) {
        synchronized(lock) {
            outbox = how(outbox)
            show()
        }
        write(OUTBOX, Outbox.serializer()) { outbox }
    }

    // Both at once, so that nothing is counted twice or missed in between. The library with the phone's changes in it
    // is the same before and after, so there is nothing new to show.
    private fun delivered(there: (Catalog) -> Catalog, left: (Outbox) -> Outbox) {
        synchronized(lock) {
            known = there(known)
            outbox = left(outbox)
            _waiting.value = outbox
        }
        write(OUTBOX, Outbox.serializer()) { outbox }
    }

    // --- Sync ---

    /** Sends what is waiting, then reads what changed. */
    suspend fun sync(server: MusicServer, everything: Boolean = false): Unit = syncing.withLock {
        open()
        copyOnce()
        var refused = send(server)
        receive(server, everything)
        // Reading can show that the server lost a write, which puts it back in the outbox.
        if (refused == null && synchronized(lock) { outbox.edits.isNotEmpty() }) refused = send(server)
        refused?.let { throw it }
    }

    /** Sends what is waiting, without reading the library again. */
    suspend fun sendWaiting(server: MusicServer): Unit = syncing.withLock {
        open()
        copyOnce()
        send(server)?.let { throw it }
    }

    private fun copyOnce() {
        val lists = synchronized(lock) { if (outbox.copied) emptyList() else known.playlists.filter { it.songIds.isNotEmpty() && it.id !in outbox.deleted } }
        if (lists.isEmpty()) return
        remember(lists)
        if (!_unsaved.value) change { it.copy(copied = true) }
    }

    /**
     * What the server refuses stays here and holds up nothing else. Returns the first refusal. Anything that says more
     * about the server than about one change, such as no connection, is thrown, and so are refusals that keep coming.
     */
    private suspend fun send(server: MusicServer): ServerError? {
        var first: ServerError? = null
        var refusals = 0
        suspend fun each(block: suspend () -> Unit) = try {
            block()
        } catch (e: ServerError) {
            if (e !is ServerError.Failed && e !is ServerError.Gone || ++refusals > MOST_REFUSALS) throw e
            first = first ?: e
        }
        for ((id, at) in synchronized(lock) { outbox.deleted.toMap() }) if (now() - at >= UNDO_TIME) each { delete(server, id) }
        for (id in synchronized(lock) { outbox.edits.keys.toList() }) {
            val edit = synchronized(lock) { outbox.edits[id] } ?: continue
            each { if (edit.isNew) create(server, id, edit) else update(server, id, edit) }
        }
        for ((songId, favourite) in synchronized(lock) { outbox.favourites.toMap() }) each {
            skipGone { server.setFavourite(songId, favourite) }
            delivered({ it.copy(songs = it.songs.map { song -> if (song.id == songId) song.copy(favourite = favourite) else song }) }) {
                if (it.favourites[songId] == favourite) it.copy(favourites = it.favourites - songId) else it
            }
        }
        for ((albumId, favourite) in synchronized(lock) { outbox.albumFavourites.toMap() }) each {
            skipGone { server.setAlbumFavourite(albumId, favourite) }
            delivered({ it.copy(albums = it.albums.map { album -> if (album.id == albumId) album.copy(favourite = favourite) else album }) }) {
                if (it.albumFavourites[albumId] == favourite) it.copy(albumFavourites = it.albumFavourites - albumId) else it
            }
        }
        for ((key, heart) in synchronized(lock) { outbox.artistFavourites.toMap() }) each {
            skipGone { server.setArtistFavourite(heart.name, heart.albumId, heart.favourite) }
            delivered({ it.copy(favouriteArtists = if (heart.favourite) it.favouriteArtists + key else it.favouriteArtists - key) }) {
                if (it.artistFavourites[key] == heart) it.copy(artistFavourites = it.artistFavourites - key) else it
            }
        }
        for (play in synchronized(lock) { outbox.plays.toList() }) each {
            skipGone { server.reportPlay(play.songId, play.at) }
            delivered({ it.copy(songs = it.songs.map { song -> if (song.id == play.songId) song.with(listOf(play)) else song }) }) {
                it.copy(plays = it.plays - play)
            }
        }
        return first
    }

    // A song that left the server takes its waiting favourite or play with it.
    private suspend fun skipGone(block: suspend () -> Unit) = try {
        block()
    } catch (e: ServerError.Gone) {
        Unit
    }

    private suspend fun delete(server: MusicServer, id: String) {
        // Someone may have added songs to it since this phone last looked.
        server.playlist(id)?.let { remember(listOf(it)) }
        try {
            skipGone { server.deletePlaylist(id) }
        } catch (e: ServerError.Failed) {
            // This server won't have it. The playlist shows again, and everything else still gets through.
            return change { it.copy(deleted = it.deleted - id) }
        }
        val gone = synchronized(lock) {
            known.playlists.firstOrNull { it.id == id }.also { known = known.copy(playlists = known.playlists.filter { it.id != id }) }
        }
        change { box ->
            // Brought back while the request was on its way: it is made again.
            val back = id !in box.deleted && gone != null
            val edit = box.edits[id]
            val made = PlaylistEdit(songs = edit?.songs ?: gone?.songIds, name = edit?.name ?: gone?.name, isNew = true)
            box.copy(deleted = box.deleted - id, edits = if (back) box.edits - id + (NEW + id to made) else box.edits)
        }
        if (synchronized(lock) { NEW + id in outbox.edits }) renumber(id, NEW + id)
        save()
    }

    private suspend fun create(server: MusicServer, id: String, edit: PlaylistEdit) {
        val name = edit.name ?: "Playlist"
        val songs = edit.songs.orEmpty()
        // Asked for before, without seeing an answer: it may be there already. What was there before the first time is not it.
        val asked = synchronized(lock) { outbox.sending[id] }
        val made = asked?.let {
            server.playlists(synchronized(lock) { known.playlists })
                .filter { it.id !in asked.before }
                .let { new ->
                    new.firstOrNull { it.name == name && asked.after.containsAll(it.songIds) }
                        // Renamed on the phone since.
                        ?: new.firstOrNull { it.songIds.isNotEmpty() && it.songIds == asked.after }
                }
        }
        val first = asked ?: Written(synchronized(lock) { known.playlists.map { it.id } }, songs, now())
        if (asked == null) change { it.copy(sending = it.sending + (id to first)) }
        val newId = made?.id ?: server.createPlaylist(name, songs)
        // From here on it is a playlist like any other, with a write that was not seen to arrive.
        synchronized(lock) { known = known.copy(playlists = known.playlists.filter { it.id != newId } + Playlist(newId, made?.name ?: name, first.after)) }
        change { box ->
            val latest = box.edits[id]
            val rest = box.copy(edits = box.edits - id, sending = box.sending - id, arrived = box.arrived + (id to newId))
            // Deleted on the phone while it was on its way.
            if (latest == null) rest.copy(deleted = rest.deleted + (newId to now()))
            else rest.copy(
                edits = rest.edits + (newId to PlaylistEdit(first.after, latest.songs.orEmpty(), latest.name.takeIf { it != (made?.name ?: name) })),
                sending = rest.sending + (newId to Written(emptyList(), first.after, now())),
            )
        }
        renumber(id, newId)
        save()
        synchronized(lock) { outbox.edits[newId] }?.let { update(server, newId, it) }
    }

    private suspend fun update(server: MusicServer, id: String, edit: PlaylistEdit) {
        val there = server.playlist(id)
        if (there == null) {
            // Deleted on the server while it was being changed here. The change is newer, so it lives on as a new playlist.
            val copy = synchronized(lock) { known.playlists.firstOrNull { it.id == id } }
            change { box ->
                val lost = PlaylistEdit(songs = edit.songs ?: copy?.songIds, name = edit.name ?: copy?.name, isNew = true)
                box.copy(edits = box.edits - id + (NEW + id to lost), sending = box.sending - id)
            }
            create(server, NEW + id, synchronized(lock) { outbox.edits.getValue(NEW + id) })
            return
        }
        if (edit.name != null && edit.name != there.name) server.renamePlaylist(id, edit.name)
        val unfinished = synchronized(lock) { outbox.sending[id] }
        val wanted = edit.songs?.let { mine ->
            if (unfinished == null) return@let mergePlaylist(edit.base, mine, there.songIds).songIds
            // The server may hold half of an earlier write, or nothing at all. Songs missing from it were not
            // removed by anybody. Only songs that write knew nothing of are someone else's doing, and stay.
            val ours = (unfinished.before + unfinished.after).toSet()
            mergePlaylist(there.songIds.filter { it in ours }, mine, there.songIds).songIds
        }
        var sent = edit
        if (wanted != null && wanted != there.songIds) {
            if (unfinished == null) remember(listOf(there))
            // Written down before anything is sent, so that whatever happens next the whole list is here.
            sent = edit.copy(base = there.songIds, songs = wanted)
            change { box ->
                val latest = box.edits[id]
                val now = when {
                    latest == null || latest == edit -> sent
                    else -> latest.copy(base = there.songIds, songs = latest.songs?.let { mergePlaylist(edit.songs, it, wanted).songIds } ?: wanted)
                }
                val before = (unfinished?.let { it.before + it.after }.orEmpty() + there.songIds).distinct()
                box.copy(edits = box.edits + (id to now), sending = box.sending + (id to Written(before, wanted, now())))
            }
            server.writePlaylist(id, wanted, there.songIds)
        }
        val after = server.playlist(id) ?: throw ServerError.Failed("The playlist could not be read back")
        if (after.songIds.isEmpty() && !wanted.isNullOrEmpty()) throw ServerError.Failed("The playlist did not arrive")
        synchronized(lock) { known = known.copy(playlists = known.playlists.map { if (it.id == id) after else it }) }
        change { box ->
            val latest = box.edits[id]
            val left = when {
                latest == null || latest == sent -> null
                else -> PlaylistEdit(
                    base = after.songIds,
                    songs = latest.songs?.let { mergePlaylist(sent.songs ?: sent.base, it, after.songIds).songIds },
                    name = latest.name.takeIf { it != edit.name },
                )
            }
            val tries = box.written[id]?.takeIf { it.after == wanted }?.tries ?: 0
            box.copy(
                edits = if (left == null) box.edits - id else box.edits + (id to left),
                sending = box.sending - id,
                written = if (wanted == null || wanted == there.songIds) box.written
                // A server that took the change and did not make it is asked again, like one that undid it.
                else box.written + (id to Written(there.songIds, if (after.songIds == there.songIds) wanted else after.songIds, now(), tries + 1)),
            )
        }
        save()
    }

    private suspend fun receive(server: MusicServer, everything: Boolean) {
        val before = synchronized(lock) { known }
        val albums = server.albums()
        // Show albums at once on the first run; the songs of a big library take longer.
        if (before.songs.isEmpty()) synchronized(lock) {
            known = known.copy(albums = albums)
            show()
        }
        // A heart on an album is no reason to read every song again.
        fun List<Album>.unmarked() = map { it.copy(favourite = false) }
        val stale = everything || !before.playsRead || albums.unmarked() != before.albums.unmarked() || now() - before.songsReadAt > SONGS_MAX_AGE
        val songs = if (stale) server.allSongs() else {
            val favourites = server.favouriteSongs()
            before.songs.map { if (it.favourite == it.id in favourites) it else it.copy(favourite = it.id in favourites) }
        }
        val lists = server.playlists(synchronized(lock) { known.playlists })
        // A server that can't say leaves the hearts as they were: the rest of the library still counts.
        val artists = try {
            server.favouriteArtists().mapTo(mutableSetOf()) { it.lowercase() }
        } catch (e: ServerError.Failed) {
            before.favouriteArtists
        } catch (e: ServerError.Gone) {
            before.favouriteArtists
        }
        synchronized(lock) {
            known = Catalog(albums, songs, lists, if (stale) now() else before.songsReadAt, playsRead = true, favouriteArtists = artists)
                .let { if (stale) it.shared() else it }
        }
        change { box -> recoverLost(box, lists) }
        save()
    }

    private fun recoverLost(box: Outbox, lists: List<Playlist>): Outbox {
        val fresh = box.written.filterValues { now() - it.at < WATCH_WRITES }
        val lost = fresh.filter { (id, write) ->
            id !in box.edits && id !in box.deleted && write.tries < MAX_TRIES && lists.firstOrNull { it.id == id }?.songIds == write.before
        }
        return box.copy(written = fresh, edits = box.edits + lost.mapValues { (_, write) -> PlaylistEdit(write.before, write.after) })
    }

    private fun remember(playlists: List<Playlist>) {
        synchronized(lock) {
            versions = (versions + playlists.map { PlaylistVersion(it.id, it.name, it.songIds, now()) })
                .filter { now() - it.at < KEEP_VERSIONS }
        }
        write(VERSIONS, ListSerializer(PlaylistVersion.serializer())) { versions }
    }

    // Must hold the lock.
    private fun show() {
        val favourites = outbox.favourites
        val lists = known.playlists.filter { it.id !in outbox.deleted }.map { list ->
            val edit = outbox.edits[list.id] ?: return@map list
            list.copy(name = edit.name ?: list.name, songIds = edit.songs ?: list.songIds)
        } + outbox.edits.filterValues { it.isNew }.map { (id, edit) -> Playlist(id, edit.name ?: "Playlist", edit.songs.orEmpty()) }
        val plays = outbox.plays.groupBy { it.songId }
        val hearted = outbox.albumFavourites
        val (liked, unliked) = outbox.artistFavourites.entries.partition { it.value.favourite }
        _catalog.value = known.copy(
            favouriteArtists = known.favouriteArtists + liked.map { it.key } - unliked.map { it.key }.toSet(),
            albums = if (hearted.isEmpty()) known.albums
            else known.albums.map { album -> hearted[album.id]?.let { album.copy(favourite = it) } ?: album },
            playlists = lists.sortedBy { Catalog.plain(it.name) },
            songs = if (favourites.isEmpty() && plays.isEmpty()) known.songs
            else known.songs.map { song ->
                val marked = favourites[song.id]?.let { song.copy(favourite = it) } ?: song
                plays[song.id]?.let { marked.with(it) } ?: marked
            },
        )
        _waiting.value = outbox
    }

    private fun Song.with(more: List<Play>) = copy(plays = plays + more.size, playedAt = maxOf(playedAt, more.maxOf { it.at }))

    private var saved: Catalog? = null // what is on disk

    // Writing tens of thousands of songs takes a while, and most reads of the server bring nothing new.
    private suspend fun save() = withContext(Dispatchers.IO) {
        synchronized(savingLibrary) {
            val value = synchronized(lock) { known }
            if (value != saved) saved = value.takeIf { write(CATALOG, Catalog.serializer()) { value } }
        }
    }

    /** Takes the library off the phone. What was done here and not sent yet, and earlier versions of playlists, stay. */
    fun forgetLibrary() {
        synchronized(savingLibrary) {
            saved = null
            File(folder, CATALOG).delete()
        }
    }

    // --- Files ---

    private fun <T> read(name: String, serializer: KSerializer<T>): T? {
        val file = File(folder, name)
        return try {
            if (file.exists()) json.decodeFromString(serializer, GZIPInputStream(file.inputStream()).reader().use { it.readText() }) else null
        } catch (e: Exception) {
            // The catalog is fetched again. Anything else exists only here, so it is put aside and not written over.
            if (name != CATALOG) file.renameTo(File(folder, "$name.unreadable-${now()}"))
            null
        }
    }

    // Written beside the old file and swapped in, so a crash never leaves half a file.
    // The value is taken inside the lock, so an older one can never land on top of a newer one.
    // The library has a lock of its own: a heart does not wait for thousands of songs to be written.
    private fun <T> write(name: String, serializer: KSerializer<T>, latest: () -> T): Boolean =
        synchronized(if (name == CATALOG) savingLibrary else savingChanges) {
            val value = synchronized(lock) { latest() }
            folder.mkdirs()
            val next = File(folder, "$name.new")
            val done = try {
                GZIPOutputStream(next.outputStream()).writer().use { it.write(json.encodeToString(serializer, value)) }
                next.renameTo(File(folder, name))
            } catch (e: IOException) {
                false
            }
            // A full phone gets the room back, and the old file stays as it was.
            if (!done) next.delete()
            _unsaved.value = !done
            done
        }

    companion object {
        /** A deleted playlist stays on the server this long, so that changing your mind costs nothing. */
        const val UNDO_TIME = 8_000L

        private const val CATALOG = "catalog"
        private const val OUTBOX = "outbox"
        private const val VERSIONS = "versions"
        private const val NEW = "new-"
        private const val MAX_PLAYS = 5000
        private const val MAX_TRIES = 4
        private const val MOST_REFUSALS = 5
        private const val WATCH_WRITES = 10 * 60_000L
        private const val SONGS_MAX_AGE = 24 * 3600_000L
        private const val KEEP_VERSIONS = 30L * 24 * 3600_000
    }
}
