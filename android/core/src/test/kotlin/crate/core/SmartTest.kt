package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SmartTest {
    private val day = 86_400_000L
    private val now = 1_000 * day

    private fun song(id: String, album: String = "old", genre: String? = "Jazz", plays: Int = 0, playedAt: Long = 0, added: Long = 0, favourite: Boolean = false) =
        Song(id, id, "Zoë $id", album, album, "Zoë", genre = genre, plays = plays, playedAt = playedAt, added = added, favourite = favourite)

    private val catalog = Catalog(
        listOf(Album("old", "old", "Zoë", 1994), Album("new", "new", "Zoë", 2021)),
        listOf(
            song("a", plays = 5, playedAt = now - day),
            song("b", "new", genre = "Rock", added = now - day),
            song("c", plays = 1, playedAt = now - 200 * day, favourite = true),
        ),
        emptyList(),
    )

    private fun ids(rules: Smart) = catalog.filled(rules.copy(order = SongOrder.TITLE.name), now).map { it.id }

    @Test fun eachRuleNarrows() {
        assertEquals(listOf("a", "b", "c"), ids(Smart("1")))
        assertEquals(listOf("a", "c"), ids(Smart("1", genre = "jazz")))
        assertEquals(listOf("b"), ids(Smart("1", artist = "zoe B")))
        assertEquals(listOf("c"), ids(Smart("1", favourites = true)))
        assertEquals(listOf("a", "c"), ids(Smart("1", decade = 1990)))
        assertEquals(listOf("b"), ids(Smart("1", addedDays = 30)))
        assertEquals(listOf("b"), ids(Smart("1", heard = Listened.NEVER.name)))
        assertEquals(listOf("a"), ids(Smart("1", heard = Listened.OFTEN.name)))
        assertEquals(listOf("c"), ids(Smart("1", heard = Listened.NOT_LATELY.name)))
        assertEquals(listOf("a"), ids(Smart("1", limit = 1)))
    }

    @Test fun listsLengthAndQualityNarrow() {
        val library = Catalog(
            catalog.albums,
            listOf(
                catalog.songs[0].copy(durationMs = 60_000, format = "FLAC"),
                catalog.songs[1].copy(durationMs = 500_000, format = "mp3"),
                catalog.songs[2],
            ),
            listOf(Playlist("p", "P", listOf("a"))),
        )
        fun of(rules: Smart) = library.filled(rules.copy(order = SongOrder.TITLE.name), now).map { it.id }
        assertEquals(listOf("b", "c"), of(Smart("1", unlisted = true)))
        assertEquals(listOf("a"), of(Smart("1", lossless = true)))
        assertEquals(listOf("a"), of(Smart("1", lasting = Lasting.SHORT.name)))
        assertEquals(listOf("b"), of(Smart("1", lasting = Lasting.LONG.name)))
    }

    @Test fun shuffledHoldsStillForADay() {
        val rules = Smart("1")
        assertEquals(catalog.filled(rules, now), catalog.filled(rules, now + day / 2))
        assertEquals(3, catalog.filled(rules, now + day).size)
    }
}
