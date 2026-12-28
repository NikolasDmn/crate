package crate.core

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Runs against the servers that testservers/start.py starts. Skipped without them. */
class RealServerTest {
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
    }

    @Test fun navidrome() = check("CRATE_TEST_NAVIDROME", ServerKind.SUBSONIC)

    @Test fun jellyfin() = check("CRATE_TEST_JELLYFIN", ServerKind.JELLYFIN)
}
