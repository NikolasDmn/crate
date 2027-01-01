package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class StatsTest {
    private fun song(id: String, album: String, artist: String) = Song(id, id, artist, album, album, artist, durationMs = 100_000)

    private val catalog = Catalog(
        albums = listOf(Album("x", "X", "Ann", genre = "Jazz"), Album("y", "Y", "Bo", genre = "Rock")),
        songs = listOf(song("1", "x", "Ann"), song("2", "x", "Ann"), song("3", "y", "Bo")),
    )

    @Test
    fun countsWhatWasPlayedMost() {
        val stats = Stats.of(listOf("3", "1", "3", "2", "3", "gone"), catalog)
        assertEquals(5, stats.plays)
        assertEquals(500_000, stats.durationMs)
        assertEquals("3" to 3, stats.songs.first().let { it.first.id to it.second })
        assertEquals(listOf("Y" to 3, "X" to 2), stats.albums.map { it.first.name to it.second })
        assertEquals(listOf("Bo" to 3, "Ann" to 2), stats.artists.map { it.first.name to it.second })
        assertEquals(listOf("Rock" to 3, "Jazz" to 2), stats.genres.map { it.first.name to it.second })
    }
}
