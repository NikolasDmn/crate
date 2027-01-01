package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SkippedTest {
    private val songs = listOf("1", "2", "3").map { Song(it, "Song $it", "A", "a", "Album", "A") }

    @Test fun songsLeftOutAreNotShuffled() = assertEquals(listOf("1", "3"), Shuffle.without(songs, setOf("2")).map { it.id })

    @Test fun whenAllAreLeftOutTheyAllPlay() = assertEquals(songs, Shuffle.without(songs, setOf("1", "2", "3")))
}
