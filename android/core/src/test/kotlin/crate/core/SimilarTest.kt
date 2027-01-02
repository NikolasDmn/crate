package crate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SimilarTest {
    private fun song(id: String, artist: String, genre: String?, album: String = "$artist album") =
        Song(id, "Title $id", artist, album, album, artist, genre = genre)

    private val jazz = (1..30).map { song("j$it", "Jazz ${it % 6}", "Jazz", "a${it % 15}") }
    private val metal = (1..30).map { song("m$it", "Metal ${it % 6}", "Metal") }
    private val library = Catalog(songs = jazz + metal)
    private fun pick(heard: List<Song>, suggested: List<String> = emptyList(), here: (Song) -> Boolean = { true }) =
        Similar.pick(library, heard, suggested, 12, emptySet(), Random(1), here)

    @Test fun `after jazz comes other jazz`() {
        val heard = jazz.take(3)
        val next = pick(heard)
        assertEquals(12, next.size)
        assertTrue(next.all { it.genre == "Jazz" && it !in heard })
        assertTrue(next.groupBy { it.albumId }.values.all { it.size <= 2 })
        assertEquals(next.size, next.distinct().size)
    }

    @Test fun `what the server suggests comes first`() {
        assertEquals(listOf("m4", "m9"), pick(jazz.take(1), listOf("m4", "unknown", "j1", "m9")).take(2).map { it.id })
    }

    @Test fun `the same song on another album is not played again`() {
        val single = song("s", "Jazz 1", "Jazz").copy(title = "Title j1")
        assertTrue(Similar.pick(Catalog(songs = listOf(single)), jazz.take(1), emptyList(), 5, emptySet()).isEmpty())
    }

    @Test fun `offline it stays with what is on the phone`() {
        val next = pick(jazz.take(1)) { it.id.endsWith("2") }
        assertTrue(next.isNotEmpty() && next.all { it.id.endsWith("2") })
    }

    // Sorting by something that changes between two looks makes Java's sort give up with an exception.
    @Test fun `a large library can be mixed any number of times`() {
        val songs = List(5_000) { Song("$it", "Title $it", "Artist ${it % 400}", "album ${it % 900}", "Album", "Artist ${it % 400}", genre = "Rock") }
        val library = Catalog(songs = songs)
        repeat(50) { seed ->
            assertEquals(40, Similar.pick(library, songs.take(1), emptyList(), 40, emptySet(), Random(seed)).size)
        }
    }
}
