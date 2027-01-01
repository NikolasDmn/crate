package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SortingTest {
    private fun album(id: String, name: String, year: Int? = null, added: Long = 0) =
        Album(id, name, "Artist $id", year, added = added)

    private fun song(id: String, album: String, track: Int, plays: Int = 0, playedAt: Long = 0, added: Long = 0) =
        Song(id, id, "Artist $album", album, "Album $album", "Artist $album", track = track, plays = plays, playedAt = playedAt, added = added)

    private val catalog = Catalog(
        listOf(album("b", "The Beta", 1999, added = 3), album("a", "Alpha", added = 1), album("c", "Gamma", 2020, added = 2)),
        listOf(
            song("two", "b", 2, plays = 4, playedAt = 10), song("one", "b", 1, plays = 4, playedAt = 20),
            song("solo", "a", 1, added = 9), song("last", "c", 1, plays = 5, playedAt = 30),
        ),
        emptyList(),
    )

    private fun albums(order: AlbumOrder) = catalog.albums(order).map { it.id }
    private fun songs(order: SongOrder) = catalog.songs(order).map { it.id }

    @Test fun albumsInEveryOrder() {
        assertEquals(listOf("a", "b", "c"), albums(AlbumOrder.NAME))
        assertEquals(listOf("a", "b", "c"), albums(AlbumOrder.ARTIST))
        assertEquals(listOf("b", "c", "a"), albums(AlbumOrder.NEWEST))
        assertEquals(listOf("c", "b", "a"), albums(AlbumOrder.YEAR))
        // Plays are counted over the whole album.
        assertEquals(listOf("b", "c", "a"), albums(AlbumOrder.MOST_PLAYED))
        assertEquals(listOf("c", "b", "a"), albums(AlbumOrder.LAST_PLAYED))
    }

    @Test fun songsInEveryOrder() {
        assertEquals(listOf("last", "one", "solo", "two"), songs(SongOrder.TITLE))
        assertEquals(listOf("solo", "one", "two", "last"), songs(SongOrder.ARTIST))
        assertEquals(listOf("solo", "last", "one", "two"), songs(SongOrder.NEWEST))
        assertEquals(listOf("last", "one", "two", "solo"), songs(SongOrder.MOST_PLAYED))
        assertEquals(listOf("last", "one", "two", "solo"), songs(SongOrder.LAST_PLAYED))
    }

    @Test fun byAlbumAndByLength() {
        assertEquals(listOf("solo", "one", "two", "last"), songs(SongOrder.ALBUM))
        val lengths = mapOf("one" to 100L, "two" to 100L, "solo" to 500L, "last" to 300L)
        val timed = Catalog(catalog.albums, catalog.songs.map { it.copy(durationMs = lengths.getValue(it.id)) }, emptyList())
        assertEquals(listOf("solo", "last", "one", "two"), timed.songs(SongOrder.LONGEST).map { it.id })
        assertEquals(listOf("a", "c", "b"), timed.albums(AlbumOrder.LONGEST).map { it.id })
    }

    @Test fun filtersByWhatWasPlayedAndHowItIsStored() {
        val mixed = Catalog(catalog.albums, catalog.songs.map { it.copy(format = if (it.albumId == "c") "mp3" else "flac") }, emptyList())
        fun kept(filter: AlbumFilter) = mixed.albums(AlbumOrder.NAME).filter { filter.keeps(it, mixed) }.map { it.id }
        assertEquals(listOf("a"), kept(AlbumFilter.Unplayed))
        assertEquals(listOf("a", "b"), kept(AlbumFilter.Flac(true)))
        assertEquals(listOf("c"), kept(AlbumFilter.Flac(false)))
    }
}
