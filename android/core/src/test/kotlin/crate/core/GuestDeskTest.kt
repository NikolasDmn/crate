package crate.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestDeskTest {
    private var time = 0L
    private val queue = mutableListOf<String>()
    private fun song(id: String) = Song(id, "Song $id", "Artist", "a", "Album", "Artist")
    private val desk = GuestDesk(
        find = { typed -> (1..60).map { song("$typed$it") } },
        known = { id -> song(id).takeIf { id.startsWith("own") } },
        coming = { queue.toSet() },
        add = { song -> song.id != "own-unplayable" && queue.add(song.id) },
    ) { time }

    @Test fun `a song is added once it was found, and only once while it is still to come`() = runBlocking {
        assertEquals("gone", desk.take("ada", "x1"))
        assertEquals(40, desk.search("x").size)
        assertEquals("added", desk.take("ada", "x1"))
        assertEquals("already", desk.take("finch", "x1"))
        queue.clear()
        assertEquals("added", desk.take("finch", "x1"))
        assertEquals("gone", desk.take("finch", "own-unplayable"))
        assertEquals(2, desk.added.value)
    }

    @Test fun `each guest has a limit of their own, for a while`() {
        repeat(10) { assertEquals("added", desk.take("ada", "own$it")) }
        assertEquals("wait", desk.take("ada", "own10"))
        assertEquals("added", desk.take("finch", "own10"))
        time += 11 * 60_000
        assertEquals("added", desk.take("ada", "own11"))
    }

    @Test fun `all of them together do not add without end`() {
        repeat(300) { assertEquals("added", desk.take("guest ${it / 10}", "own$it")) }
        assertEquals("full", desk.take("another", "own300"))
        assertTrue(queue.size == 300)
    }
}
