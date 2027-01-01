package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowseTest {
    private fun album(id: String, year: Int?, artist: String = "A") = Album(id, "Album $id", artist, year)
    private fun song(artist: String, genre: String?, n: Int) = Song("$artist$n", "Song $n", artist, artist, artist, artist, genre = genre)

    @Test fun albumsAreGroupedByDecadeLatestFirst() {
        val decades = Decade.of(listOf(album("1", 1994), album("2", 2001), album("3", null), album("4", 1990), album("5", 0)))
        assertEquals(listOf("2000s", "1990s"), decades.map { it.label })
        assertEquals(listOf("4", "1"), decades[1].albums.map { it.id })
    }

    @Test fun artistsWithTheSameGenresComeClosestFirst() {
        val songs = listOf(
            song("Mine", "Jazz", 1), song("Mine", "Soul", 2),
            song("Both", "jazz", 1), song("Both", "Soul", 2),
            song("Half", "Jazz", 1), song("Half", "Metal", 2),
            song("Other", "Metal", 1), song("Untagged", null, 1),
        )
        val library = Catalog(songs.map { Album(it.albumId, it.album, it.artist) }.distinct(), songs, emptyList())
        assertEquals(listOf("Both", "Half"), Similar.artists(library, "mine").map { it.name })
        assertEquals(emptyList<Artist>(), Similar.artists(library, "Untagged"))
    }
}
