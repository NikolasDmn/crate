package crate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeTest {
    private val day = 24 * 3600_000L
    private val now = 2_000 * day

    private fun song(album: Int, n: Int, plays: Int = 0, daysAgo: Int = 0, favourite: Boolean = false) = Song(
        "$album-$n", "Song $n", "Artist $album", "$album", "Album $album", "Artist $album",
        plays = plays, playedAt = if (plays > 0) now - daysAgo * day else 0, favourite = favourite,
    )

    private fun library(songs: List<Song>) = Catalog(
        albums = songs.map { it.albumId }.distinct().map { Album(it, "Album $it", "Artist $it", added = it.toLong()) }, songs = songs,
    )

    @Test fun `a library nobody has played yet shows what is new and nothing about habits`() {
        val home = Home.of(library((1..5).flatMap { a -> (1..3).map { song(a, it) } }), now)
        assertEquals(listOf("5", "4", "3", "2", "1"), home.added.map { it.id })
        assertEquals(setOf(Mix.EVERYTHING), home.mixes.keys)
        assertTrue(home.played.isEmpty() && home.forgotten.isEmpty() && home.unheard.isEmpty() && home.artists.isEmpty())
    }

    @Test fun `albums go to the rows that fit how they were listened to`() {
        val lately = (1..3).map { song(it, 1, plays = 10 - it, daysAgo = it) }
        val longAgo = (4..6).map { song(it, 1, plays = 4, daysAgo = 90) }
        val never = (7..9).map { song(it, 1) }
        val home = Home.of(library(lately + longAgo + never), now)
        assertEquals(listOf("1", "2", "3"), home.played.take(3).map { it.id })
        assertEquals(setOf("4", "5", "6"), home.forgotten.map { it.id }.toSet())
        assertEquals(setOf("7", "8", "9"), home.unheard.map { it.id }.toSet())
        assertEquals("Artist 1", home.artists.first().name)
        assertEquals("1-1", home.mixes.getValue(Mix.MOST_PLAYED).first().id)
        assertEquals(3, home.mixes.getValue(Mix.UNHEARD).size)
        assertFalse(Mix.FAVOURITES in home.mixes)
        // The same all day, so the page doesn't jump about.
        assertEquals(home, Home.of(library(lately + longAgo + never), now + 1))
    }

    @Test fun `without a connection only what is here is offered`() {
        val songs = (1..6).map { song(it, 1, plays = 1, daysAgo = it) }
        val home = Home.of(library(songs), now) { it.albumId.toInt() > 3 }
        assertEquals(listOf("4", "5", "6"), home.played.map { it.id })
        assertEquals(3, home.mixes.getValue(Mix.EVERYTHING).size)
    }
}
