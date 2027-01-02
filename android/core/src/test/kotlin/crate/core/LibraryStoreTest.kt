package crate.core

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class LibraryStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private var time = 1_000_000_000_000L
    private val server = FakeServer()
    private fun store() = LibraryStore(folder.root) { time }
    private fun LibraryStore.sync() = runBlocking { sync(server) }
    private fun LibraryStore.list(id: String) = catalog.value!!.playlists.first { it.id == settled(id) }.songIds.joinToString("")

    @Test fun `the library is there after a restart without the server`() {
        store().sync()
        val again = store().also { runBlocking { it.open() } }
        assertEquals(6, again.catalog.value!!.songs.size)
        assertEquals("abc", again.list("mix"))
    }

    @Test fun `a library that did not change is not written again`() {
        val store = store()
        store.sync()
        val file = File(folder.root, "catalog")
        file.delete()
        store.sync()
        assertFalse(file.exists())
        store.editPlaylist("mix") { it + "d" }
        store.sync()
        assertTrue(file.exists())
    }

    @Test fun `a write that dies after emptying the playlist loses nothing`() {
        val store = store()
        store.sync()
        store.editPlaylist("mix") { listOf("c", "b", "a", "d") }
        server.lists["mix"] = "Mix" to listOf("a", "b", "c", "e") // e came from elsewhere
        server.halfway = emptyList()
        assertThrows(ServerError.Unreachable::class.java) { store.sync() }
        assertEquals(emptyList<String>(), server.lists.getValue("mix").second)
        // The app was closed, and someone put a song on the empty list meanwhile.
        val again = store()
        runBlocking { again.open() }
        assertEquals("abcde", again.list("mix").toList().sorted().joinToString(""))
        again.editPlaylist("mix") { it - "a" }
        server.lists["mix"] = "Mix" to listOf("f")
        again.sync()
        assertEquals("bcdef", server.lists.getValue("mix").second.sorted().joinToString(""))
        assertTrue(again.waiting.value.isEmpty)
        assertEquals(listOf("a", "b", "c", "e"), again.versionsOf("mix").first().songIds)
    }

    @Test fun `a write that leaves half the playlist is finished later`() {
        val store = store()
        store.sync()
        store.editPlaylist("mix") { it + "d" }
        server.halfway = listOf("a")
        assertThrows(ServerError.Unreachable::class.java) { store.sync() }
        store.sync()
        assertEquals(listOf("a", "b", "c", "d"), server.lists.getValue("mix").second)
    }

    @Test fun `every playlist is copied once before crate changes any`() {
        val store = store()
        store.sync()
        store.sync()
        store.sync()
        assertEquals(listOf("a", "b", "c"), store.versionsOf("mix").single().songIds)
    }

    @Test fun `changes that cannot be read are put aside, not written over`() {
        store().sync()
        File(folder.root, "outbox").writeText("half a fi")
        val store = store()
        runBlocking { store.open() }
        store.setFavourite("a", true)
        val aside = folder.root.listFiles()!!.single { it.name.startsWith("outbox.unreadable") }
        assertEquals("half a fi", aside.readText())
    }

    @Test fun `signing out keeps what was not sent`() {
        val store = store()
        store.sync()
        store.editPlaylist("mix") { it + "d" }
        store.forgetLibrary()
        val back = store()
        back.sync()
        assertEquals(listOf("a", "b", "c", "d"), server.lists.getValue("mix").second)
    }

    @Test fun `an edit made offline survives a restart and is merged later`() {
        store().sync()
        server.offline = true
        store().apply {
            runBlocking { open() }
            editPlaylist("mix") { it - "b" + "d" }
            assertEquals("acd", list("mix"))
            assertThrows(ServerError.Unreachable::class.java) { sync() }
        }
        server.lists["mix"] = "Mix" to listOf("a", "b", "c", "e")
        server.offline = false
        val store = store()
        store.sync()
        val merged = server.lists.getValue("mix").second
        assertEquals(setOf("a", "c", "d", "e"), merged.toSet())
        assertEquals(merged.joinToString(""), store.list("mix"))
        assertTrue(store.waiting.value.isEmpty)
        assertEquals(listOf("a", "b", "c", "e"), store.versionsOf("mix").first().songIds)
    }

    @Test fun `taking a change back leaves a song that came in between`() {
        val store = store()
        store.sync()
        store.editPlaylist("mix") { it - "b" }
        store.editPlaylist("mix") { it + "d" }
        store.changePlaylist("mix", listOf("a", "c"), listOf("a", "b", "c"))
        assertEquals("abcd", store.list("mix"))
    }

    @Test fun `a change made while the last one is being sent is not lost`() {
        val store = store()
        store.sync()
        store.editPlaylist("mix") { it + "d" }
        server.onWrite = {
            server.onWrite = {}
            store.editPlaylist("mix") { it + "e" }
        }
        store.sync()
        assertEquals("abcde", store.list("mix"))
        store.sync()
        assertEquals(listOf("a", "b", "c", "d", "e"), server.lists.getValue("mix").second)
    }

    @Test fun `a playlist made offline is created once and can be edited before and after`() {
        val store = store()
        store.sync()
        val id = store.createPlaylist(" Kitchen ", listOf("a"))
        store.editPlaylist(id) { it + "b" }
        store.sync()
        store.editPlaylist(id) { it + "c" }
        assertEquals("abc", store.list(id))
        store.sync()
        assertEquals("Kitchen" to listOf("a", "b", "c"), server.lists.getValue(store.settled(id)))
        assertEquals(2, server.lists.size)
    }

    @Test fun `a playlist deleted on the server while edited here lives on`() {
        val store = store()
        store.sync()
        store.editPlaylist("mix") { it + "d" }
        server.lists.remove("mix")
        store.sync()
        assertEquals("Mix" to listOf("a", "b", "c", "d"), server.lists.values.single())
    }

    @Test fun `a playlist deleted on the server goes when nothing changed here`() {
        val store = store()
        store.sync()
        server.lists.remove("mix")
        store.sync()
        assertTrue(store.catalog.value!!.playlists.isEmpty())
    }

    @Test fun `a deleted playlist can be brought back before the server hears of it`() {
        val store = store()
        store.sync()
        store.editPlaylist("mix") { it + "d" }
        store.deletePlaylist("mix")
        assertTrue(store.catalog.value!!.playlists.isEmpty())
        val reopened = store()
        reopened.sync()
        assertTrue("still gone after a restart", reopened.catalog.value!!.playlists.isEmpty())
        assertEquals("the server keeps it for now", 1, server.lists.size)
        reopened.restorePlaylist(reopened.deletedPlaylists().single())
        reopened.sync()
        assertEquals("abcd", reopened.list("mix"))
        assertEquals(listOf("a", "b", "c", "d"), server.lists.getValue("mix").second)
        assertTrue(reopened.deletedPlaylists().isEmpty())
    }

    @Test fun `a deleted playlist can be made again once it left the server`() {
        val store = store()
        store.sync()
        store.deletePlaylist("mix")
        time += LibraryStore.UNDO_TIME
        server.lists["mix"] = "Mix" to listOf("a", "b", "c", "e")
        store.sync()
        assertTrue(server.lists.isEmpty())
        val copy = store.deletedPlaylists().single()
        assertEquals("with what was added elsewhere", listOf("a", "b", "c", "e"), copy.songIds)
        store.restorePlaylist(copy)
        store.sync()
        assertEquals("Mix" to copy.songIds, server.lists.values.single())
        assertTrue(store.deletedPlaylists().isEmpty())
        assertTrue("its earlier versions came along", store.versionsOf(server.lists.keys.single()).isNotEmpty())
    }

    @Test fun `a playlist brought back while it is being deleted is made again`() {
        val store = store()
        store.sync()
        store.deletePlaylist("mix")
        time += LibraryStore.UNDO_TIME
        server.onDelete = { store.restorePlaylist(store.deletedPlaylists().single()) }
        store.sync()
        assertEquals("Mix" to listOf("a", "b", "c"), server.lists.values.single())
        assertEquals(1, store.catalog.value!!.playlists.size)
    }

    @Test fun `a playlist the server will not delete shows again`() {
        val store = store()
        store.sync()
        store.deletePlaylist("mix")
        time += LibraryStore.UNDO_TIME
        server.onDelete = { throw ServerError.Failed("HTTP 403") }
        store.sync()
        assertEquals("abc", store.list("mix"))
        assertTrue(store.waiting.value.isEmpty)
    }

    @Test fun `a playlist that never reached the server is deleted on the phone alone`() {
        val store = store()
        store.sync()
        val id = store.createPlaylist("New", listOf("a"))
        store.deletePlaylist(id)
        assertTrue(store.waiting.value.isEmpty)
        store.restorePlaylist(store.deletedPlaylists().single())
        store.sync()
        assertEquals(listOf("Mix", "New"), server.lists.values.map { it.first })
    }

    @Test fun `a write the server forgets is sent again, but not for ever`() {
        val store = store()
        store.sync()
        store.editPlaylist("mix") { it.reversed() }
        runBlocking { store.sendWaiting(server) }
        server.lists["mix"] = "Mix" to listOf("a", "b", "c")
        store.sync()
        assertEquals(listOf("c", "b", "a"), server.lists.getValue("mix").second)
        repeat(10) {
            server.lists["mix"] = "Mix" to listOf("a", "b", "c")
            store.sync()
        }
        assertEquals(listOf("a", "b", "c"), server.lists.getValue("mix").second)
    }

    @Test fun `a new playlist is made once, also when the answer gets lost`() {
        val store = store()
        store.sync()
        val id = store.createPlaylist("Kitchen", listOf("a", "b"))
        server.onCreate = { throw ServerError.Unreachable(IOException()) }
        assertThrows(ServerError.Unreachable::class.java) { store.sync() }
        store.editPlaylist(id) { it + "c" }
        store.renamePlaylist(id, "Cooking")
        server.onCreate = {}
        // The app was closed meanwhile.
        val again = store()
        again.sync()
        assertEquals(listOf("Mix" to listOf("a", "b", "c"), "Cooking" to listOf("a", "b", "c")), server.lists.values.toList())
        assertEquals("abc", again.list(id))
        assertTrue(again.waiting.value.isEmpty)
    }

    @Test fun `a new playlist is made once, also when it cannot be read back`() {
        val store = store()
        store.sync()
        store.createPlaylist("Kitchen", listOf("a", "b"))
        server.onCreate = { server.offline = true }
        runCatching { store.sync() }
        server.onCreate = {}
        server.offline = false
        store.sync()
        assertEquals(listOf("a", "b"), server.lists.values.single { it.first == "Kitchen" }.second)
    }

    @Test fun `a second playlist with the same name is not taken for the first`() {
        val store = store()
        store.sync()
        repeat(2) { store.createPlaylist("Mix", listOf("a")) }
        store.sync()
        assertEquals(3, server.lists.size)
        assertEquals(3, store.catalog.value!!.playlists.size)
    }

    @Test fun `a playlist deleted while it is being made does not come back`() {
        val store = store()
        store.sync()
        val id = store.createPlaylist("Kitchen", listOf("a"))
        server.onCreate = { server.onCreate = {}; store.deletePlaylist(id) }
        store.sync()
        assertEquals(1, store.catalog.value!!.playlists.size)
        time += LibraryStore.UNDO_TIME
        store.sync()
        assertEquals(setOf("mix"), server.lists.keys)
    }

    @Test fun `the id of a playlist made on the phone is known after a restart`() {
        val store = store()
        store.sync()
        val id = store.createPlaylist("Kitchen", listOf("a"))
        store.sync()
        val again = store().also { runBlocking { it.open() } }
        assertEquals(store.settled(id), again.settled(id))
        assertFalse(again.settled(id) == id)
    }

    @Test fun `a change the server takes but does not make is sent again`() {
        val store = store()
        store.sync()
        store.editPlaylist("mix") { it + "d" }
        server.deaf = 2
        store.sync()
        store.sync()
        store.sync()
        assertEquals(listOf("a", "b", "c", "d"), server.lists.getValue("mix").second)
        assertEquals("abcd", store.list("mix"))
    }

    @Test fun `a playlist the server refuses does not hold up the rest`() {
        server.lists["other"] = "Other" to listOf("a")
        val store = store()
        store.sync()
        store.editPlaylist("mix") { it + "d" }
        store.editPlaylist("other") { it + "b" }
        store.setFavourite("c", true)
        server.refused = "mix"
        server.lists["new"] = "New" to listOf("f")
        assertThrows(ServerError.Failed::class.java) { store.sync() }
        assertEquals(listOf("a", "b"), server.lists.getValue("other").second)
        assertEquals(setOf("c"), server.favourites)
        assertEquals("what is new on the server arrives", "f", store.list("new"))
        assertEquals("the change stays on the phone", "abcd", store.list("mix"))
        server.refused = null
        store.sync()
        assertEquals(listOf("a", "b", "c", "d"), server.lists.getValue("mix").second)
    }

    @Test fun `someone putting the old order back later is respected`() {
        val store = store()
        store.sync()
        store.editPlaylist("mix") { it.reversed() }
        store.sync()
        time += 3600_000
        server.lists["mix"] = "Mix" to listOf("a", "b", "c")
        store.sync()
        assertEquals("abc", store.list("mix"))
    }

    @Test fun `favourites and plays wait for the server and are sent once`() {
        val store = store()
        store.sync()
        server.offline = true
        store.setFavourite("a", true)
        store.addPlay("b")
        store.addPlay("gone")
        assertTrue(store.catalog.value!!.song("a")!!.favourite)
        assertEquals(1, store.catalog.value!!.song("b")!!.plays)
        assertThrows(ServerError.Unreachable::class.java) { store.sync() }
        server.offline = false
        store.sync()
        store.sync()
        assertEquals(setOf("a"), server.favourites)
        assertEquals(listOf("b" to time), server.plays)
        // Still one after it was sent, whether or not the songs were read again.
        assertEquals(1, store.catalog.value!!.song("b")!!.plays)
        assertEquals(time, store.catalog.value!!.song("b")!!.playedAt)
        assertTrue(store.catalog.value!!.song("a")!!.favourite)
    }

    @Test fun `a heart on an album waits for the server and reads no songs again`() {
        val store = store()
        store.sync()
        server.offline = true
        store.setAlbumFavourite("one", true)
        assertTrue(store.catalog.value!!.album("one")!!.favourite)
        server.offline = false
        store.sync()
        store.sync()
        assertEquals(setOf("one"), server.heartedAlbums)
        assertTrue(store.waiting.value.isEmpty)
        assertTrue(store.catalog.value!!.album("one")!!.favourite)
        // Hearted elsewhere and taken back there.
        server.heartedAlbums.clear()
        store.sync()
        assertFalse(store.catalog.value!!.album("one")!!.favourite)
        assertEquals(1, server.fullReads)
    }

    @Test fun `every song is only read again when albums changed or a day has passed`() {
        val store = store()
        repeat(3) { store.sync() }
        assertEquals(1, server.fullReads)
        time += 25 * 3600_000L
        store.sync()
        assertEquals(2, server.fullReads)
    }

    @Test fun `search ignores accents and puts names first`() {
        val song = Song("1", "Hoppípolla", "Sigur Rós", "x", "Takk...", "Sigur Rós")
        val other = Song("2", "Ros", "Someone", "y", "Other", "Someone")
        val catalog = Catalog(albums = listOf(Album("x", "Takk...", "Sigur Rós")), songs = listOf(song, other))
        assertEquals(listOf("2", "1"), catalog.search("ros").songs.map { it.id })
        assertEquals(listOf("1"), catalog.search("sigur hoppi").songs.map { it.id })
        assertEquals("Sigur Rós", catalog.search("SIGUR").artists.single().name)
        assertTrue(catalog.search("  ").isEmpty)
    }

    @Test
    fun aHeartOnAnArtistShowsAtOnceAndReachesTheServer() = runBlocking {
        val store = store()
        val server = FakeServer()
        store.sync(server)
        store.setArtistFavourite("Artist", "one", true)
        assertEquals(setOf("artist"), store.catalog.value!!.favouriteArtists)
        server.offline = true
        runCatching { store.sendWaiting(server) }
        assertTrue(server.heartedArtists.isEmpty())
        server.offline = false
        store.sync(server)
        assertEquals(setOf("Artist"), server.heartedArtists)
        assertEquals(setOf("artist"), store.catalog.value!!.favouriteArtists)
        // Taken away elsewhere.
        server.heartedArtists.clear()
        store.sync(server)
        assertTrue(store.catalog.value!!.favouriteArtists.isEmpty())
    }

    private inner class FakeServer : MusicServer {
        var offline = false
        var fullReads = 0
        var onWrite = {}

        /** The next write stops with the playlist like this. */
        var halfway: List<String>? = null
        val lists = mutableMapOf("mix" to ("Mix" to listOf("a", "b", "c")))
        val favourites = mutableSetOf<String>()
        val heartedArtists = mutableSetOf<String>()
        override suspend fun favouriteArtists() = online { heartedArtists.toSet() }
        override suspend fun setArtistFavourite(name: String, albumId: String, favourite: Boolean) = online {
            if (favourite) heartedArtists += name else heartedArtists -= name
            Unit
        }
        val plays = mutableListOf<Pair<String, Long>>()
        private val songs = "abcdef".map { Song("$it", "Song $it", "Artist", "one", "One", "Artist") }

        private fun <T> online(answer: () -> T): T = if (offline) throw ServerError.Unreachable(IOException()) else answer()

        override val session = Session(ServerKind.SUBSONIC, "https://x/", "x", "x", token = "t", deviceId = "d")
        override val authHeader = null
        override suspend fun albums() = online { listOf(Album("one", "One", "Artist", songCount = 6, favourite = "one" in heartedAlbums)) }
        override suspend fun songs(album: Album) = allSongs()
        override suspend fun allSongs() = online { fullReads++; songs.map { it.copy(favourite = it.id in favourites) } }
        override suspend fun playlists(known: List<Playlist>) = online { lists.map { (id, list) -> Playlist(id, list.first, list.second) } }
        override suspend fun playlist(id: String) = online { lists[id]?.let { Playlist(id, it.first, it.second) } }
        override suspend fun createPlaylist(name: String, songIds: List<String>) = online {
            "made-${lists.size}".also { lists[it] = name to songIds; onCreate() }
        }
        override suspend fun renamePlaylist(id: String, name: String) = online { lists[id] = name to lists.getValue(id).second }
        var onDelete = {}
        var onCreate = {}

        /** So many writes are answered and not made. */
        var deaf = 0

        /** The playlist that can't be written. */
        var refused: String? = null
        override suspend fun deletePlaylist(id: String) = online { onDelete(); lists.remove(id); Unit }
        override suspend fun writePlaylist(id: String, songIds: List<String>, before: List<String>) = online {
            if (id == refused) throw ServerError.Failed("HTTP 400")
            if (deaf > 0) { deaf--; return@online }
            halfway?.let { lists[id] = lists.getValue(id).first to it; halfway = null; throw ServerError.Unreachable(IOException()) }
            lists[id] = lists.getValue(id).first to songIds
            onWrite()
        }
        val heartedAlbums = mutableSetOf<String>()
        override suspend fun setAlbumFavourite(albumId: String, favourite: Boolean) {
            online { if (favourite) heartedAlbums += albumId else heartedAlbums -= albumId }
        }
        override suspend fun favouriteSongs() = online { favourites.toSet() }
        override suspend fun setFavourite(songId: String, favourite: Boolean) {
            online { if (favourite) favourites += songId else favourites -= songId }
        }
        override suspend fun reportPlay(songId: String, atMs: Long) {
            online { if (songs.none { it.id == songId }) throw ServerError.Gone() else plays += songId to atMs }
        }
        override suspend fun similar(songId: String, count: Int) = emptyList<String>()
        override suspend fun lyrics(songId: String) = emptyList<LyricLine>()
        override fun streamUrl(songId: String) = "https://x/".toHttpUrl()
        override fun smallUrl(songId: String) = "https://x/".toHttpUrl()
        override fun castUrl(songId: String, convert: Boolean) = "https://x/".toHttpUrl()
        override fun coverUrl(coverId: String, size: Int) = "https://x/".toHttpUrl()
    }
}
