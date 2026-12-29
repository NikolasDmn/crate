package crate.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayDiaryTest {
    private val web = MockWebServer()
    private val http = OkHttpClient()
    private val plays = listOf(
        Heard("Low Tide", "The Commuters", "Night Bus Home", 200_000, 1_700_000_000_500),
        Heard("Søvn & 夢", "Ada Finch", "", 0, 1_700_000_300_000),
    )

    @After fun stop() = web.close()

    private fun serve(answer: (RecordedRequest) -> MockResponse) {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request)
        }
        web.start()
    }

    private fun reply(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).setHeader("Content-Type", "application/json").body(body).build()

    private val home get() = web.url("/").toString()

    private fun fields(request: RecordedRequest) =
        "http://x/?${request.body!!.utf8()}".toHttpUrl().let { url -> url.queryParameterNames.associateWith { url.queryParameter(it)!! } }

    @Test fun `listenbrainz checks the token, then takes plays`() = runBlocking {
        serve { request ->
            assertEquals("Token abc", request.headers["Authorization"])
            if (request.url.encodedPath.endsWith("validate-token")) reply("""{"valid":true,"user_name":"sam"}""") else reply("""{"status":"ok"}""")
        }
        // Maloja has its ListenBrainz address below a path.
        val link = ListenBrainz.connect(home + "apis/listenbrainz", " abc ", http)
        assertEquals("sam", link.userName)
        assertTrue(ListenBrainz(link, http).send(plays))
        assertEquals("/apis/listenbrainz/1/validate-token", web.takeRequest().url.encodedPath)
        val sent = web.takeRequest()
        assertEquals("/apis/listenbrainz/1/submit-listens", sent.url.encodedPath)
        val body = json.parseToJsonElement(sent.body!!.utf8()).jsonObject
        assertEquals("import", body.str("listen_type"))
        val (first, second) = body["payload"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1_700_000_000L, first.long("listened_at"))
        assertEquals("Night Bus Home", first.obj("track_metadata")!!.str("release_name"))
        assertEquals("Søvn & 夢", second.obj("track_metadata")!!.str("track_name"))
        assertFalse("release_name" in second.obj("track_metadata")!!)
    }

    @Test fun `a wrong listenbrainz token is reported as such`() {
        serve { reply("""{"valid":false}""") }
        assertThrows(ServerError.WrongLogin::class.java) { runBlocking { ListenBrainz.connect(home, "abc", http) } }
    }

    @Test fun `plays listenbrainz can't read are not worth a second try, a busy server is`() {
        var code = 400
        serve { reply("{}", code) }
        val diary = ListenBrainz(ListenBrainzLink(home, "abc", "sam"), http)
        assertFalse(runBlocking { diary.send(plays) })
        code = 429
        assertThrows(ServerError.Failed::class.java) { runBlocking { diary.send(plays) } }
        code = 401
        assertThrows(ServerError.WrongLogin::class.java) { runBlocking { diary.send(plays) } }
    }

    @Test fun `last fm signs in on its own page and gets signed plays`() = runBlocking {
        var allowed = false
        serve { request ->
            val sent = fields(request)
            assertEquals(LastFm.signature(sent - "api_sig" - "format", "shh"), sent["api_sig"])
            assertFalse("the secret stays here", "shh" in sent.values)
            when (sent["method"]) {
                "auth.getToken" -> reply("""{"token":"tok"}""")
                "auth.getSession" -> if (allowed) reply("""{"session":{"name":"sam","key":"sess"}}""") else reply("""{"error":14,"message":"no"}""", 403)
                else -> {
                    assertEquals("sess", sent["sk"])
                    assertEquals("Søvn & 夢", sent["track[1]"])
                    assertEquals("1700000000", sent["timestamp[0]"])
                    reply("""{"scrobbles":{"@attr":{"accepted":2,"ignored":0}}}""")
                }
            }
        }
        val begun = LastFm.begin(" key ", "shh", http, home.trimEnd('/'))
        assertEquals("https://www.last.fm/api/auth/?api_key=key&token=tok", begun.allowPage)
        assertNull(LastFm.finish(begun, http))
        allowed = true
        val link = LastFm.finish(begun, http)!!
        assertEquals("sam", link.userName)
        assertTrue(LastFm(link, http).send(plays))
    }

    @Test fun `the last fm signature is the documented one`() {
        // md5("api_keyxxxxxxxxxxmethodauth.getSessiontokenyyyyyyilovecher")
        val fields = mapOf("method" to "auth.getSession", "token" to "yyyyyy", "api_key" to "xxxxxxxxxx")
        assertEquals("b87d61da3cda91a8b6746c4aef55d6f8", LastFm.signature(fields, "ilovecher"))
    }

    @Test fun `last fm trouble is tried again, a withdrawn permission is not`() {
        var error = 11
        serve { reply("""{"error":$error,"message":"no"}""", 400) }
        val diary = LastFm(LastFmLink("k", "s", session = "x", baseUrl = home.trimEnd('/')), http)
        assertThrows(ServerError.Failed::class.java) { runBlocking { diary.send(plays) } }
        error = 9
        assertThrows(ServerError.WrongLogin::class.java) { runBlocking { diary.send(plays) } }
        error = 6
        assertFalse(runBlocking { diary.send(plays) })
    }
}
