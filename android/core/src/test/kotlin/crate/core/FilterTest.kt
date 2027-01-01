package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class FilterTest {
    private val library = Catalog(
        albums = listOf(
            Album("1", "One", "Ana", year = 1999, genre = "Jazz"),
            Album("2", "Two", "Bo", year = 2004, genre = "jazz", favourite = true),
            Album("3", "Three", "Bo", year = 2011),
        ),
        songs = listOf(Song("s", "S", "Ana", "1", "One", "Ana", plays = 4)),
        playlists = listOf(Playlist("a", "A", listOf("s")), Playlist("b", "B", listOf("s", "s")), Playlist("c", "C")),
    )

    private fun kept(filter: AlbumFilter) = library.albums.filter { filter.keeps(it, library) }.map { it.id }

    @Test fun `albums are filtered by heart, decade and genre`() {
        assertEquals(listOf("2"), kept(AlbumFilter.Hearted))
        assertEquals(listOf("1"), kept(AlbumFilter.Decade(1990)))
        assertEquals(listOf("1", "2"), kept(AlbumFilter.Genre("Jazz")))
        assertEquals(
            listOf("All albums", "Favourites", "2010s", "2000s", "1990s"),
            library.albumFilters().filter { it !is AlbumFilter.Genre }.map { it.label },
        )
    }

    @Test fun `playlists and artists can be listed other ways`() {
        assertEquals(listOf("c", "a", "b"), library.playlists(ListOrder.PLAYED, mapOf("c" to 2, "a" to 1)).map { it.id })
        assertEquals(listOf("b", "a", "c"), library.playlists(ListOrder.LONGEST, emptyMap()).map { it.id })
        assertEquals(listOf("Ana", "Bo"), library.artists(ArtistOrder.MOST_PLAYED).map { it.name })
        assertEquals(listOf("Bo", "Ana"), library.artists(ArtistOrder.MOST_ALBUMS).map { it.name })
    }
}
