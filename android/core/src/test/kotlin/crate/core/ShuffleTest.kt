package crate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ShuffleTest {
    private fun songs(artist: String, count: Int, album: String = "$artist album") =
        List(count) { Song("$artist-$album-$it", "Title $it", artist, album, album, artist) }

    private fun spread(songs: List<Song>, seed: Int, after: Song? = null) = Shuffle.spread(songs, { it }, after, Random(seed))

    @Test fun `no artist comes twice in a row`() {
        val songs = songs("A", 10) + songs("B", 6) + songs("C", 5)
        repeat(200) { seed ->
            val mixed = spread(songs, seed)
            assertEquals(songs.toSet(), mixed.toSet())
            assertEquals(songs.size, mixed.size)
            assertTrue(mixed.zipWithNext().none { (a, b) -> a.artist == b.artist })
        }
    }

    @Test fun `an artist with most of the songs is spread as far as it goes`() {
        val songs = songs("A", 8) + songs("B", 3)
        repeat(100) { seed ->
            assertEquals(4, spread(songs, seed).zipWithNext().count { (a, b) -> a.artist == b.artist })
        }
    }

    @Test fun `one artist has its albums taken in turns`() {
        val songs = songs("A", 4, "one") + songs("A", 4, "two")
        repeat(100) { seed ->
            assertTrue(spread(songs, seed).zipWithNext().none { (a, b) -> a.albumId == b.albumId })
        }
    }

    @Test fun `it does not follow the playing song with the same artist`() {
        val songs = songs("A", 3) + songs("B", 3)
        repeat(100) { seed -> assertEquals("B", spread(songs, seed, after = songs.first()).first().artist) }
    }

    @Test fun `it still varies`() {
        val songs = songs("A", 3) + songs("B", 3) + songs("C", 3)
        assertTrue((0..50).map { spread(songs, it) }.distinct().size > 40)
    }

    @Test fun `nothing and one song stay as they are`() {
        assertEquals(emptyList<Song>(), spread(emptyList(), 1))
        assertEquals(songs("A", 1), spread(songs("A", 1), 1))
    }
}
