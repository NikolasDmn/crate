package crate.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Runs against the servers that testservers/start.py starts. Skipped without them. */
class RealServerTest {
    @get:Rule val folder = TemporaryFolder()
    private val http = OkHttpClient()
    private val connector = Connector(http, "test")

    private fun check(variable: String, kind: ServerKind) = runBlocking {
        val address = System.getenv(variable)
        assumeTrue("$variable is not set", address != null)
        assertThrows(ServerError.WrongLogin::class.java) {
            runBlocking { connector.signIn(address, "tester", "wrong", "crate-test") }
        }
        val session = connector.signIn(address, "tester", "tester-password", "crate-test")
        assertEquals(kind, session.kind)
        val server = musicServer(session, http, "test")
        val album = server.albums().single { it.name == "Continuous" }
        assertEquals("Test Signal", album.artist)
        val songs = server.songs(album)
        assertEquals(listOf("Part 1", "Part 2", "Part 3"), songs.map { it.title })
        assertEquals("flac", songs[0].format)
        assertTrue(songs[0].durationMs in 5_000..12_000)

        fun get(url: okhttp3.HttpUrl): ByteArray {
            val request = Request.Builder().url(url).apply { server.authHeader?.let { header("Authorization", it) } }.build()
            return http.newCall(request).execute().use { assertEquals(200, it.code); it.body.bytes() }
        }
        val original = File(System.getenv("CRATE_TEST_MUSIC"), "Test Signal/Continuous/01.flac").readBytes()
        assertArrayEquals("the stream must be the untouched file", original, get(server.streamUrl(songs[0].id)))
        assertTrue(get(server.coverUrl(album.coverId!!)).size > 500)

        val small = get(server.smallUrl(songs[0].id))
        val rate = small.size * 8L / songs[0].durationMs
        assertTrue("192 kbit/s, was $rate", rate in 180..205)

        // What a speaker fetches by itself, with nothing but the address.
        fun bare(url: okhttp3.HttpUrl) = http.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.bytes() }
        assertArrayEquals(original, bare(server.castUrl(songs[0].id, convert = false)).second)
        assertEquals(200, bare(server.coverUrl(album.coverId!!)).first)
        val converted = bare(server.castUrl(songs[0].id, convert = true)).second
        val start = converted.take(3).map { it.toInt() and 0xff }
        assertTrue("an MP3 starts with ID3 or a frame", start == listOf(0x49, 0x44, 0x33) || (start[0] == 0xff && start[1] and 0xe0 == 0xe0))
        syncBothWays(server)
    }

    /** Two phones and one server: every edit must end up the same everywhere. */
    private suspend fun syncBothWays(server: MusicServer) {
        val one = LibraryStore(folder.newFolder())
        val two = LibraryStore(folder.newFolder())
        one.sync(server)
        // Without the ones CrateServerTest adds.
        val songs = one.catalog.value!!.songs.filter { it.artist != "The Uploaders" }
        assertEquals(15, songs.size)
        assertEquals(5, songs.distinctBy { it.album }.size)
        assertEquals("Continuous", songs.single { it.title == "Part 2" }.album)
        assertTrue(songs.all { it.coverId != null && it.durationMs > 0 && it.sizeBytes > 0 && it.added > 0 })

        fun LibraryStore.list(id: String) = catalog.value!!.playlists.single { it.id == one.settled(id) }
        val (a, b, c, d, e) = songs.map { it.id }
        val name = "Sync & test ${System.nanoTime()}"
        val id = one.createPlaylist(name, listOf(a, b, a, c)) // the same song twice, on purpose
        one.sync(server)
        two.sync(server)
        assertEquals(listOf(a, b, a, c), two.list(id).songIds)
        assertEquals(name, two.list(id).name)
        assertTrue(two.list(id).editable)
        delay(SETTLE)

        // One phone reorders and removes while the other adds.
        one.editPlaylist(id) { listOf(c, a, b) }
        two.editPlaylist(one.settled(id)) { it + d }
        two.sync(server)
        one.sync(server)
        delay(SETTLE)
        one.sync(server)
        two.sync(server)
        assertEquals(listOf(c, d, a, b), one.list(id).songIds)
        assertEquals(one.list(id), two.list(id))

        one.renamePlaylist(id, "$name, renamed")
        one.editPlaylist(id) { emptyList() }
        one.sync(server)
        delay(SETTLE)
        one.sync(server)
        two.sync(server)
        assertEquals(emptyList<String>(), two.list(id).songIds)
        assertEquals("$name, renamed", two.list(id).name)

        // Small changes, one of each kind, as Jellyfin gets them.
        val eight = songs.take(8).map { it.id }
        one.editPlaylist(id) { eight }
        one.sync(server)
        for (next in listOf(eight + songs[8].id, listOf(eight[7]) + eight.dropLast(1), eight.shuffled().drop(2) + songs[9].id, listOf(e))) {
            one.editPlaylist(id) { next }
            one.sync(server)
            assertEquals(next, server.playlist(one.settled(id))!!.songIds)
        }
        delay(SETTLE)
        two.sync(server)
        assertEquals(listOf(e), two.list(id).songIds)

        // Long enough that it does not fit in an address.
        val long = List(400) { songs[it % songs.size].id }
        one.editPlaylist(id) { long }
        one.sync(server)
        delay(SETTLE)
        two.sync(server)
        assertEquals(long, two.list(id).songIds)

        val plays = one.catalog.value!!.song(e)!!.plays
        one.setFavourite(e, true)
        one.addPlay(e)
        one.sync(server)
        two.sync(server, everything = true)
        val played = two.catalog.value!!.song(e)!!
        assertEquals(plays + 1, played.plays)
        assertTrue("played just now, was ${played.playedAt}", System.currentTimeMillis() - played.playedAt in 0..60_000)
        assertTrue(two.catalog.value!!.song(e)!!.favourite)
        one.setFavourite(e, false)
        val album = server.albums().first().id
        server.setAlbumFavourite(album, true)
        assertEquals(listOf(album), server.albums().filter { it.favourite }.map { it.id })
        server.setAlbumFavourite(album, false)
        assertEquals(emptyList<String>(), server.albums().filter { it.favourite }.map { it.id })
        val liked = server.albums().single { it.name == "Continuous" }
        server.setArtistFavourite(liked.artist, liked.id, true)
        assertEquals(setOf(liked.artist), server.favouriteArtists())
        server.setArtistFavourite(liked.artist, liked.id, false)
        assertEquals(emptySet<String>(), server.favouriteArtists())
        one.sync(server)
        assertTrue(one.waiting.value.isEmpty)
        assertEquals(emptySet<String>(), server.favouriteSongs())
        // Which songs is up to the server, but the ids have to be ones the library knows.
        val alike = server.similar(e, 10)
        println("SIMILAR ${server.session.kind}: ${alike.size}")
        assertTrue(alike.all { one.catalog.value!!.song(it) != null })
        val found = songs.associate { it.title to server.lyrics(it.id) }
        assertEquals(listOf<Long?>(0, 2_500, 5_000), found.getValue("Part 1").map { it.atMs })
        assertEquals("with a little noise", found.getValue("Part 1")[1].text)
        assertEquals(emptyList<LyricLine>(), found.getValue("Part 2"))
        assertEquals(null, server.playlist("00000000000000000000000000000000"))

        val gone = one.settled(id)
        server.deletePlaylist(gone)
        assertEquals(null, server.playlist(gone))
        assertTrue(server.playlists().none { it.id == gone })
        // A song's id where a playlist's belongs must not cost anyone the song.
        try {
            server.deletePlaylist(e)
        } catch (wrong: ServerError) {
            println("DELETE ${server.session.kind}: $wrong")
        }
        assertTrue(server.allSongs().any { it.id == e })
    }

    private companion object {
        const val SETTLE = 6_000L
    }

    @Test fun navidrome() = check("CRATE_TEST_NAVIDROME", ServerKind.SUBSONIC)

    @Test fun jellyfin() = check("CRATE_TEST_JELLYFIN", ServerKind.JELLYFIN)
}
