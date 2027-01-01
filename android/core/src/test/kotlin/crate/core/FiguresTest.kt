package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class FiguresTest {
    private fun song(id: String, format: String?, plays: Int) =
        Song(id, "Song $id", "A", "a", "Album", "A", durationMs = 1_800_000, format = format, sizeBytes = 10, plays = plays)

    @Test fun countsWhatIsThere() {
        val songs = listOf(song("1", "flac", 1), song("2", "mp3", 0), song("3", "FLAC", 0), song("4", null, 2))
        val figures = Figures.of(Catalog(listOf(Album("a", "Album", "A")), songs, emptyList()))
        assertEquals(4, figures.songs)
        assertEquals(1, figures.albums)
        assertEquals(1, figures.artists)
        assertEquals(2L, figures.hours)
        assertEquals(40L, figures.bytes)
        assertEquals(2, figures.lossless)
        assertEquals(2, figures.neverPlayed)
        assertEquals(listOf("FLAC" to 2, "MP3" to 1), figures.formats)
    }
}
