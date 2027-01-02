package crate.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Another network can have some other device at the music server's address. */
class OtherNetworkTest {
    private val web = MockWebServer()

    @After fun stop() = web.close()

    private fun serve(answer: (String) -> MockResponse) {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request.url.encodedPath)
        }
        web.start()
    }

    private fun reply(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).setHeader("Content-Type", "application/json").body(body).build()

    private fun server(kind: ServerKind) = musicServer(
        Session(kind, web.url("/").toString(), "Attic", "sam", userId = "u", token = "t", salt = "s", deviceId = "d"),
        OkHttpClient(), "test",
    )

    private fun assertRefused(kind: ServerKind) {
        val server = server(kind)
        assertThrows(ServerError::class.java) { runBlocking { server.albums() } }
        assertThrows(ServerError::class.java) { runBlocking { server.allSongs() } }
        assertThrows(ServerError::class.java) { runBlocking { server.playlists() } }
        assertThrows(ServerError::class.java) { runBlocking { server.playlist("1") } }
    }

    @Test fun `an answer with nothing in it is not an empty library`() {
        serve { reply("") }
        ServerKind.entries.forEach(::assertRefused)
    }

    @Test fun `an answer about something else is not an empty library`() {
        var body = "{}"
        serve { reply(body) }
        for (other in listOf("{}", "[]", "null", "\"ok\"", """{"Items":{}}""", """{"Items":[{"Type":"Audio"}]}""")) {
            body = other
            ServerKind.entries.forEach(::assertRefused)
        }
    }

    @Test fun `a proxy whose server is away does not refuse a change`() {
        serve { MockResponse.Builder().code(502).setHeader("Content-Type", "text/html").body("<h1>Bad gateway</h1>").build() }
        for (kind in ServerKind.entries) assertThrows(ServerError.Unreachable::class.java) { runBlocking { server(kind).setFavourite("1", true) } }
    }

    @Test fun `only crate itself ends the connection to crate`() {
        var answer = MockResponse.Builder().code(401).body("").build()
        serve { answer }
        val crate = CrateServer(CrateLink(web.url("/").toString(), "key"), OkHttpClient())
        val song = Song("yt:abc", "Night train", "Ada", "", "YouTube", "Ada")
        for (code in listOf(401, 404, 502, 530)) {
            answer = MockResponse.Builder().code(code).setHeader("Content-Type", "text/plain").body("away").build()
            assertThrows("$code", ServerError.Unreachable::class.java) { runBlocking { crate.keep(song) } }
        }
        answer = reply("""{"detail":"This phone isn't connected"}""", 401)
        assertThrows(ServerError.WrongLogin::class.java) { runBlocking { crate.extras() } }
        answer = reply("""{"detail":"not found"}""", 404)
        assertThrows(ServerError.Gone::class.java) { runBlocking { crate.extras() } }
        answer = reply("""{"detail":"YouTube gave no answer"}""", 502)
        assertThrows(ServerError.Failed::class.java) { runBlocking { crate.extras() } }
    }

    @Test fun `a web server without the song does not say that the song is gone`() {
        serve { reply("", 404) }
        assertThrows(ServerError.NotAMusicServer::class.java) {
            runBlocking { server(ServerKind.JELLYFIN).setFavourite("1", true) }
        }
    }

    @Test fun `jellyfin says itself that a song is gone`() {
        serve { path -> if (path == "/System/Info/Public") reply("""{"ProductName":"Jellyfin Server"}""") else reply("", 404) }
        assertThrows(ServerError.Gone::class.java) {
            runBlocking { server(ServerKind.JELLYFIN).setFavourite("1", true) }
        }
    }

    @Test fun `an empty library is still an empty library`() {
        serve { reply("""{"Items":[],"TotalRecordCount":0}""") }
        assertEquals(emptyList<Album>(), runBlocking { server(ServerKind.JELLYFIN).albums() })
        assertTrue(runBlocking { server(ServerKind.JELLYFIN).playlists() }.isEmpty())
    }

    @Test fun `a request that is not needed any more ends at once`() {
        serve { MockResponse.Builder().headersDelay(20, TimeUnit.SECONDS).build() }
        val server = server(ServerKind.JELLYFIN)
        val began = System.nanoTime()
        var failed: Throwable? = null
        runBlocking {
            val asking = launch { try { server.albums() } catch (e: Throwable) { failed = e } }
            withContext(Dispatchers.IO) { web.takeRequest() }
            asking.cancelAndJoin()
        }
        assertTrue("$failed", failed is CancellationException)
        assertTrue(System.nanoTime() - began < 5_000_000_000)
    }
}
