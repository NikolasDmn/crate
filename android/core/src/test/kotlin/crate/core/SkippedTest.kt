package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SkippedTest {
    private val songs = listOf("1", "2", "3").map { Song(it, "Song $it", "A", "a", "Album", "A") }

    @Test fun songsLeftOutAreNotShuffled() = assertEquals(listOf("1", "3"), Shuffle.without(songs, setOf("2")).map { it.id })

    @Test fun songsLeftOutAreNotSimilarToAnything() {
        val library = Catalog(listOf(Album("a", "Album", "A")), songs)
        assertEquals(listOf("3"), Similar.pick(library, songs.take(1), listOf("2"), 10, setOf("2")).map { it.id })
    }

    @Test fun shuffledAlbumsComeWithoutThem() {
        val other = Song("4", "Song 4", "B", "b", "Other", "B")
        val library = Catalog(listOf(Album("a", "Album", "A"), Album("b", "Other", "B")), songs + other)
        assertEquals(setOf("1", "3"), Shuffle.albums(library, setOf("2", "4")).mapTo(mutableSetOf()) { it.id })
        assertEquals(listOf("4"), Shuffle.albums(library, emptySet()) { it.albumId == "b" }.map { it.id })
    }

    @Test fun whenAllAreLeftOutTheyAllPlay() = assertEquals(songs, Shuffle.without(songs, setOf("1", "2", "3")))
}
