package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ReleasedTest {
    private val now = 1_798_800_000_000L // January 2027

    private fun library(vararg years: Int?) = Catalog(
        years.mapIndexed { i, year -> Album("$i", "Album $i", "A", year, added = i.toLong()) },
        years.indices.map { Song("s$it", "Song", "A", "$it", "Album $it", "A") },
        emptyList(),
    )

    @Test fun thisYearsAndLastYearsAlbumsNewestFirst() =
        assertEquals(listOf("3", "2", "0"), Home.of(library(2026, 2020, 2026, 2027, null, 2031), now).released.map { it.id })

    @Test fun aRowTooShortIsLeftOut() = assertEquals(emptyList<Album>(), Home.of(library(2026, 2020), now).released)
}
