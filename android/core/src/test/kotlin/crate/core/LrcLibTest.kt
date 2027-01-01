package crate.core

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

class LrcLibTest {
    private val song = Song("1", "A & B", "Artist", "a", "Album", "Artist", durationMs = 213_400)

    @Test fun timedLinesAreReadInOrder() {
        val lines = LrcLib.timed("[ar:Someone]\n[00:12.5] second\n[00:01.250][01:00] first\nno time\n[00:20]")
        assertEquals(listOf(1_250L, 12_500L, 20_000L, 60_000L), lines.map { it.atMs })
        assertEquals(listOf("first", "second", "", "first"), lines.map { it.text })
    }

    @Test fun asksByNameAndTakesWhatThereIs() = runBlocking {
        val web = MockWebServer()
        web.start()
        try {
            val lyrics = LrcLib(OkHttpClient(), web.url("/"))
            web.enqueue(MockResponse.Builder().body("""{"syncedLyrics":null,"plainLyrics":"one\ntwo"}""").build())
            assertEquals(listOf(LyricLine("one"), LyricLine("two")), lyrics.lyrics(song))
            val asked = web.takeRequest().url
            assertEquals("/api/get", asked.encodedPath)
            assertEquals("A & B", asked.queryParameter("track_name"))
            assertEquals("213", asked.queryParameter("duration"))
            web.enqueue(MockResponse.Builder().code(404).body("{}").build())
            assertEquals(emptyList<LyricLine>(), lyrics.lyrics(song))
        } finally {
            web.close()
        }
    }
}
