package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class OrderedTest {
    private fun song(title: String, artist: String, plays: Int = 0) = Song(title, title, artist, "a", "Album", artist, plays = plays)
    private val list = listOf(song("Cedar", "Bo", 1), song("Alder", "Cy", 5), song("Birch", "Al"))

    @Test fun aListIsLookedAtInAnotherOrderWithoutChangingIt() {
        assertEquals(listOf("Alder", "Birch", "Cedar"), list.ordered(SongOrder.TITLE).map { it.title })
        assertEquals(listOf("Birch", "Cedar", "Alder"), list.ordered(SongOrder.ARTIST).map { it.title })
        assertEquals(listOf("Alder", "Cedar", "Birch"), list.ordered(SongOrder.MOST_PLAYED).map { it.title })
        assertEquals(listOf("Cedar", "Alder", "Birch"), list.map { it.title })
    }
}
