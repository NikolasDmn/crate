package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerAddressTest {
    private fun tried(typed: String) = ServerAddress.candidates(typed).map { it.toString() }

    @Test fun `internet addresses are only tried over https`() =
        assertEquals(listOf("https://music.example.com/"), tried("music.example.com"))

    @Test fun `home addresses fall back to http`() {
        assertEquals(listOf("https://192.168.1.5:4533/", "http://192.168.1.5:4533/"), tried("192.168.1.5:4533"))
        assertEquals(listOf("https://nas:8096/", "http://nas:8096/"), tried(" nas:8096/ "))
        assertEquals(2, tried("nas.local").size)
        assertEquals(1, tried("172.32.0.1").size)
    }

    @Test fun `a typed scheme is respected`() =
        assertEquals(listOf("http://music.example.com/"), tried("http://music.example.com"))

    @Test fun `web page paths are dropped and base paths kept`() {
        assertEquals(listOf("https://example.com/jellyfin/"), tried("https://example.com/jellyfin/web/index.html#!/home"))
        assertEquals(listOf("https://example.com/"), tried("https://example.com/app/#/album"))
    }

    @Test fun `nonsense is refused`() {
        assertEquals(emptyList<String>(), tried(""))
        assertEquals(emptyList<String>(), tried("my server"))
        assertEquals(emptyList<String>(), tried("ftp://example.com"))
    }
}
