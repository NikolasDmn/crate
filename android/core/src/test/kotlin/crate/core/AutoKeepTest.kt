package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoKeepTest {
    private val albums = (1..12).map { Album("$it", "Album $it", "Ana", added = it.toLong(), favourite = it == 2) }
    private val library = Catalog(
        albums, albums.map { Song("s${it.id}", "Song ${it.id}", "Ana", it.id, it.name, "Ana", favourite = it.id == "1", plays = if (it.id == "3") 5 else 0) },
    )

    private fun of(vararg kept: String) = AutoKeep.songs(library, kept.toSet()).map { it.id }.toSet()

    @Test fun `each set brings its own songs`() {
        assertEquals(emptySet<String>(), of("some-playlist"))
        assertEquals(setOf("s1", "s2"), of(AutoKeep.FAVOURITES))
        assertEquals((3..12).map { "s$it" }.toSet(), of(AutoKeep.NEWEST))
        assertEquals(setOf("s3"), of(AutoKeep.MOST_PLAYED))
        assertEquals(setOf("s1", "s2", "s3"), of(AutoKeep.FAVOURITES, AutoKeep.MOST_PLAYED))
    }
}
