package crate.core

import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class ConnectorTest {
    private val web = MockWebServer()
    private val connector = Connector(OkHttpClient(), "test")

    @After fun stop() = web.close()

    private fun serve(answer: (String) -> MockResponse) {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request.url.encodedPath)
        }
        web.start()
    }

    private fun reply(body: String, type: String = "application/json", code: Int = 200) =
        MockResponse.Builder().code(code).setHeader("Content-Type", type).body(body).build()

    private fun signIn() = runBlocking { connector.signIn(web.url("/").toString(), "sam", "hunter2", "device") }

    @Test fun `subsonic sign in never sends or keeps the password`() {
        serve { path ->
            if (path == "/rest/ping.view") reply("""{"subsonic-response":{"status":"ok","type":"navidrome"}}""")
            else reply("nope", "text/plain", 404)
        }
        val session = signIn()
        assertEquals("Navidrome", session.serverName)
        assertFalse(session.token.contains("hunter2"))
        repeat(web.requestCount) { assertFalse(web.takeRequest().url.toString().contains("hunter2")) }
    }

    @Test fun `a wrong subsonic password is reported as such`() {
        serve { path ->
            if (path == "/rest/ping.view") reply("""{"subsonic-response":{"status":"failed","error":{"code":40}}}""")
            else reply("nope", "text/plain", 404)
        }
        assertThrows(ServerError.WrongLogin::class.java) { signIn() }
    }

    @Test fun `a login page in front of the server is recognised`() {
        serve { reply("<html>Sign in</html>", "text/html; charset=utf-8") }
        assertThrows(ServerError.LoginPageInFront::class.java) { signIn() }
    }

    @Test fun `a jellyfin nobody named is called jellyfin, not by its container's id`() {
        var name = "4b6df8643dc5"
        serve { path ->
            if (path == "/System/Info/Public") reply("""{"ProductName":"Jellyfin Server","ServerName":"$name"}""")
            else reply("""{"AccessToken":"t","User":{"Id":"u","Name":"sam"}}""")
        }
        assertEquals("Jellyfin", signIn().serverName)
        name = "Attic"
        assertEquals("Attic", signIn().serverName)
    }

    @Test fun `another web server is not a music server`() {
        serve { reply("nope", "text/plain", 404) }
        assertThrows(ServerError.NotAMusicServer::class.java) { signIn() }
    }

    @Test fun `long album lists are read page by page`() {
        serve { reply("") }
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val offset = request.url.queryParameter("offset")!!.toInt()
                val albums = (offset until minOf(offset + PAGE, PAGE + 3)).joinToString(",") { """{"id":"$it","name":"A$it"}""" }
                return reply("""{"subsonic-response":{"status":"ok","albumList2":{"album":[$albums]}}}""")
            }
        }
        val session = Session(ServerKind.SUBSONIC, web.url("/").toString(), "x", "sam", token = "t", salt = "s", deviceId = "d")
        assertEquals(PAGE + 3, runBlocking { musicServer(session, OkHttpClient(), "test").albums() }.size)
    }

    @Test fun `a jellyfin song shows its own cover before the album's`() {
        val songs = """{"Items":[
            {"Id":"own","AlbumId":"pool","AlbumPrimaryImageTag":"a","ImageTags":{"Primary":"b"}},
            {"Id":"bare","AlbumId":"pool","AlbumPrimaryImageTag":"a","ImageTags":{}},
            {"Id":"none","AlbumId":"plain"}]}"""
        serve { reply(songs) }
        val session = Session(ServerKind.JELLYFIN, web.url("/").toString(), "x", "sam", token = "t", userId = "u", deviceId = "d")
        val server = musicServer(session, OkHttpClient(), "test")
        assertEquals(listOf("own", "pool", null), runBlocking { server.allSongs() }.map { it.coverId })
    }

    @Test fun `loose songs on jellyfin are not one album, real albums still are`() {
        val albums = """{"Items":[
            {"Id":"pool","Name":"Some Single","AlbumArtist":"crate"},
            {"Id":"untagged","Name":"Folder"},
            {"Id":"band","Name":"Crate Digging","AlbumArtist":"Crate"}]}"""
        val songs = """{"Items":[
            {"Id":"one","AlbumId":"pool","AlbumArtist":"crate","Artists":["Ada"],"AlbumNormalizationGain":-3},
            {"Id":"two","AlbumId":"pool","AlbumArtist":"crate","Album":"Some Single","Artists":["Ada"]},
            {"Id":"three","AlbumId":"untagged"},
            {"Id":"four","AlbumId":"band","AlbumArtist":"Crate","AlbumNormalizationGain":-3}]}"""
        serve { reply("") }
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                reply(if (request.url.queryParameter("includeItemTypes") == "MusicAlbum") albums else songs)
        }
        val session = Session(ServerKind.JELLYFIN, web.url("/").toString(), "x", "sam", token = "t", userId = "u", deviceId = "d")
        val server = musicServer(session, OkHttpClient(), "test")
        assertEquals(listOf("untagged", "band"), runBlocking { server.albums() }.map { it.id })
        val read = runBlocking { server.allSongs() }
        assertEquals(listOf("loose:one", "loose:two", "untagged", "band"), read.map { it.albumId })
        assertEquals(listOf("Ada", "Ada"), read.take(2).map { it.albumArtist })
        assertEquals(listOf(null, -3f), listOf(read[0].albumGain, read[3].albumGain))
        assertEquals(listOf(false, false, true, true), read.map { it.hasAlbum })
    }
}
