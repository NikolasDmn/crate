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

    @Test fun `what was heard lately comes after the rest`() {
        val heard = songs("A", 3).map { it.copy(playedAt = 500) }
        val rest = songs("A", 4, "other").map { it.copy(playedAt = 50) } + songs("B", 5)
        repeat(100) { seed ->
            val mixed = Shuffle.fresh(heard + rest, { it }, since = 100, chance = Random(seed))
            assertEquals(rest.toSet(), mixed.take(9).toSet())
            assertEquals(heard.toSet(), mixed.drop(9).toSet())
        }
    }

    @Test fun `when everything was heard lately, all of it is mixed`() {
        val heard = (songs("A", 4) + songs("B", 4)).map { it.copy(playedAt = 500) }
        val orders = (0..50).map { Shuffle.fresh(heard, { song -> song }, since = 100, chance = Random(it)) }
        assertTrue(orders.all { it.toSet() == heard.toSet() } && orders.toSet().size > 10)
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

    @Test fun `of a large library only as many as wanted are drawn, and still from all of it`() {
        val heard = songs("A", 30).map { it.copy(playedAt = 500) }
        val rest = (1..40).flatMap { songs("Artist $it", 5) }
        val seen = (0..50).flatMapTo(mutableSetOf()) { seed ->
            val mixed = Shuffle.fresh(heard + rest, { it }, since = 100, chance = Random(seed), most = 50)
            assertEquals(50, mixed.toSet().size)
            assertTrue(mixed.none { it in heard } && mixed.zipWithNext().none { (a, b) -> a.artist == b.artist })
            mixed
        }
        assertEquals(rest.toSet(), seen)
        val few = Shuffle.fresh(heard + rest, { it }, since = 100, chance = Random(1), most = 210)
        assertEquals(rest.toSet(), few.take(200).toSet())
        assertEquals(10, few.count { it in heard })
    }
}
