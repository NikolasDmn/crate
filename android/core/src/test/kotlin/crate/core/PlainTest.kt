package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class PlainTest {
    @Test fun `the quick way and the thorough way agree on plain letters`() {
        val letters = (0 until 128).map { it.toChar() }
        val chance = Random(7)
        val made = List(5000) { String(CharArray(chance.nextInt(12)) { letters[chance.nextInt(letters.size)] }) }
        val written = listOf("", "  ", "Don't Stop", "AC/DC", "...And Justice", "R&B  (Remix) - 2", "x_y", "'")
        (written + made).forEach { assertEquals(it, Catalog.plainAny(it), Catalog.plain(it)) }
    }

    @Test fun `other letters still go the thorough way`() {
        assertEquals("sigur ros", Catalog.plain("Sigur Rós"))
        assertEquals("dont stop", Catalog.plain("Don’t Stop!"))
    }
}
