package crate.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.URL

/**
 * Against testservers/crate_server.py: the real crate server, with songs made on the
 * spot where it would ask YouTube. Skipped when CRATE_TEST_CRATE is not set.
 */
class CrateServerTest {
    private val address = System.getenv("CRATE_TEST_CRATE").orEmpty()
    private val http = OkHttpClient()

    private fun code() = URL("$address/test/code").readText()

    @Test fun `a guest's questions reach the phone and its answers reach the guest`(): Unit = runBlocking {
        assumeTrue(address.isNotEmpty())
        val crate = CrateServer(CrateServer.connect("$address/", code(), "Guest host", http), http)
        assertTrue(crate.extras().guests)
        val token = crate.openGuests()
        val page = crate.guestPage(token)

        suspend fun ask(url: String) = async(Dispatchers.IO) { http.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { it.body.string() } }

        val searched = ask("$page?q=night")
        val asked = crate.guestAsks(token).single()
        assertEquals("night", asked.search)
        crate.answerGuest(token, asked.id, songs = listOf(Song("yt:abc", "Night <train>", "Ada", "", "YouTube", "Ada")))
        val shown = searched.await()
        assertTrue("Night &lt;train&gt;" in shown)
        assertTrue("(YouTube)" in shown)

        // A desk answers by itself.
        val added = mutableListOf<String>()
        val desk = GuestDesk({ listOf(Song("7", "Slow $it", "Ada", "", "", "Ada")) }, { null }, { added.toSet() }, { added.add(it.id) })
        val serving = launch(Dispatchers.IO) { desk.serve(crate, token) }
        assertTrue("Slow train" in ask("$page?q=train").await())
        val add = okhttp3.Request.Builder().url(page).post(okhttp3.FormBody.Builder().add("id", "7").add("q", "").build()).build()
        assertTrue("Added to the queue" in withContext(Dispatchers.IO) { http.newCall(add).execute().use { it.body.string() } })
        assertEquals(listOf("7"), added)
        serving.cancel()

        crate.closeGuests(token)
        assertTrue("ended" in ask(page).await())
        crate.leave()
    }

    @Test fun `a song picked on the web page reaches the phone`(): Unit = runBlocking {
        assumeTrue(address.isNotEmpty())
        val crate = CrateServer(CrateServer.connect("$address/", code(), "At a desk", http), http)
        assertTrue(crate.extras().queue)
        val token = crate.openGuests(own = true)
        fun pick(song: String) = async(Dispatchers.IO) {
            val request = okhttp3.Request.Builder().url("$address/listen/api/queue").post(song.toRequestBody("application/json".toMediaType())).build()
            http.newCall(request).execute().use { it.code }
        }

        val asked = mutableListOf<GuestAsk>()
        val serving = launch(Dispatchers.IO) {
            serveAsks(crate, token, own = true) { ask ->
                asked += ask
                crate.answerGuest(token, ask.id, said = "added")
            }
        }
        assertEquals(200, pick("""{"item_id":"abc123"}""").await())
        assertEquals(200, pick("""{"video_id":"video000001","title":"Lantern","artist":"Ada","duration_ms":1000}""").await())
        serving.cancel()
        assertEquals(listOf("abc123", null), asked.map { it.song })
        val video = asked.last().video!!
        assertTrue(video.isVideo)
        assertEquals("Lantern by Ada, 1000", "${video.title} by ${video.artist}, ${video.durationMs}")
        crate.closeGuests(token)
        assertEquals(409, pick("""{"item_id":"abc123"}""").await())
        crate.leave()
    }

    @Test fun `pair, search, play, keep and leave`(): Unit = runBlocking {
        assumeTrue(address.isNotEmpty())
        val code = code()
        val link = CrateServer.connect("$address/", code.lowercase(), "Test phone", http)
        val again = assertThrows(ServerError.Failed::class.java) { runBlocking { CrateServer.connect(address, code, "Another", http) } }
        assertTrue(again.message!!.contains("run out"))

        val crate = CrateServer(link, http)
        assertTrue(crate.extras().youtube)
        val found = crate.searchVideos("night train")
        assertEquals(found.distinctBy { it.id }, found)
        val song = found.first()
        assertTrue(song.isVideo)
        assertEquals("night train one", song.title)

        val audio = crate.audioOf(song.id)
        assertTrue(crate.owns(audio))
        assertFalse(crate.owns("https://example.com/app/api/x".toHttpUrl()))
        val request = okhttp3.Request.Builder().url(audio).header("Authorization", crate.authHeader).build()
        http.newCall(request).execute().use {
            assertEquals(200, it.code)
            assertTrue(it.body.bytes().size > 10_000)
        }

        // A speaker gets the song from a signed link, with no key.
        val speaker = okhttp3.Request.Builder().url(crate.speakerUrl(song.id)).build()
        http.newCall(speaker).execute().use {
            assertEquals(200, it.code)
            assertTrue(it.body.bytes().size > 10_000)
        }
        assertTrue(crate.extras().speakersPlayVideos)

        // The stand-in has one song that is played a lot, once it was kept.
        assertTrue(crate.extras().upgrades)
        while (crate.keep(song) is Keeping.Working) Thread.sleep(500)
        URL("$address/test/upgrade?video=${song.id.removePrefix("yt:")}").readText()
        val list = crate.upgrades()
        assertTrue(list.canAsk)
        val pick = list.open.single()
        assertEquals("night train one" to 34, pick.title to pick.plays)
        assertEquals(emptyList<Upgrade>(), crate.upgrade(pick.id, UpgradeStep.NOT_NOW).open)
        assertEquals(pick, crate.upgrade(pick.id, UpgradeStep.BRING_BACK).open.single())
        assertEquals(Upgrade.State.LOOKING, crate.upgrade(pick.id, UpgradeStep.GET).asked.single().state)
        // The server looks after it has answered, so the result can take a moment.
        repeat(50) { if (crate.upgrades().asked.single().state == Upgrade.State.LOOKING) Thread.sleep(100) }
        assertEquals(Upgrade.State.UNSURE, crate.upgrades().asked.single().state)
        assertEquals(pick.id, crate.confirm(pick.id, right = false).open.single().id)
        URL("$address/test/upgrade?video=${song.id.removePrefix("yt:")}&gone=true").readText()

        crate.leave()
        assertThrows(ServerError.WrongLogin::class.java) { runBlocking { crate.extras() } }
    }

    private fun env(name: String) = System.getenv(name).orEmpty()

    @Test fun `the account on the music server is enough`(): Unit = runBlocking {
        val navidrome = env("CRATE_TEST_NAVIDROME")
        assumeTrue(address.isNotEmpty() && navidrome.isNotEmpty())
        val session = Connector(http, "test").signIn(navidrome, "tester", "tester-password", "device-crate")
        val crate = CrateServer(CrateServer.connect(address, session, "Test phone", http), http)
        assertTrue(crate.extras().youtube)
        crate.leave()

        val wrong = assertThrows(ServerError.Failed::class.java) {
            runBlocking { CrateServer.connect(address, session.copy(token = "0".repeat(32)), "Test phone", http) }
        }
        assertTrue(wrong.message!!.contains("couldn't confirm this account"))
        val other = assertThrows(ServerError.Failed::class.java) {
            runBlocking { CrateServer.connect(address, session.copy(kind = ServerKind.JELLYFIN), "Test phone", http) }
        }
        assertTrue(other.message!!.contains("uses another music library"))
        // Something else at the address is found out before any sign-in is sent.
        assertThrows(ServerError::class.java) { runBlocking { CrateServer.connect(navidrome, session, "Test phone", http) } }
    }

    @Test fun `an address without crate says so`() {
        assertThrows(ServerError.BadAddress::class.java) { runBlocking { CrateServer.connect("  ", "x", "y", http) } }
        assertThrows(ServerError.Unreachable::class.java) { runBlocking { CrateServer.connect("http://localhost:9", "x", "y", http) } }
    }
}
