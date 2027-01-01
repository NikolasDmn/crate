package crate.core

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class GuestServerTest {
    private val songs = listOf(Song("1", "Night <Drive>", "Ada & Finch", "x", "Album", "Ada"))
    private val added = mutableListOf<String>()
    private var time = 0L
    private val desk = GuestDesk(
        { typed -> songs.filter { typed.lowercase() in it.title.lowercase() } + Song("yt:v", "Elsewhere", "Bo", "", "YouTube", "Bo") },
        { id -> songs.firstOrNull { it.id == id } }, { added += it.id }, { time },
    )
    private val server = GuestServer(InetAddress.getByName("127.0.0.1"), desk, { time })
    private val http = OkHttpClient.Builder().followRedirects(false).build()

    @After fun close() = server.close()

    private fun get(url: String) = http.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.string() }

    private fun add(id: String) = http.newCall(
        Request.Builder().url(server.address).post(FormBody.Builder().add("id", id).add("q", "night").build()).build(),
    ).execute().use { it.code to it.header("Location").orEmpty().substringAfter("said=") }

    @Test fun `a guest finds a song and adds it`() {
        val (code, page) = get("${server.address}?q=night")
        assertEquals(200, code)
        assertTrue("Night &lt;Drive&gt;" in page)
        assertTrue("Ada &amp; Finch" in page)
        assertFalse("<Drive>" in page)
        assertEquals(303 to "added", add("1"))
        assertEquals(listOf("1"), added)
        assertEquals(1, desk.added.value)
    }

    @Test fun `a song that is not in the library can be added once a search has shown it`() {
        assertEquals("gone", desk.take("a", "yt:v"))
        desk.search("night")
        assertEquals("added", desk.take("a", "yt:v"))
        assertEquals(listOf("yt:v"), added)
    }

    @Test fun `nothing answers without the secret`() {
        val root = server.address.substringBeforeLast('/')
        assertEquals(404, get("$root/").first)
        assertEquals(404, get("$root/${"0".repeat(24)}?q=night").first)
    }

    @Test fun `a guest can't flood the queue or add what is not there`() {
        assertEquals("gone", add("nope").second)
        repeat(10) { assertEquals("added", add("1").second) }
        assertEquals("wait", add("1").second)
        time += 61_000
        assertEquals("added", add("1").second)
        assertEquals(11, added.size)
    }

    @Test fun `the link ends after some hours`() {
        time += 7 * 3600_000L
        assertEquals(404, get(server.address).first)
    }
}
