package crate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossfadeTest {
    private fun song(album: String, seconds: Int) = Song(
        id = "$album$seconds", title = "t", artist = "a", albumId = album, album = album, albumArtist = "a", durationMs = seconds * 1000L,
    )

    @Test
    fun `only songs of different albums overlap`() {
        assertEquals(6_000, Crossfade.overlapMs(song("a", 200), song("b", 200), 6))
        assertEquals(0, Crossfade.overlapMs(song("a", 200), song("a", 200), 6))
        assertEquals(0, Crossfade.overlapMs(song("a", 200), song("b", 200), 0))
    }

    @Test
    fun `crate's loose songs overlap even in one album`() {
        val loose = song("pool", 200).copy(albumArtist = "crate")
        assertEquals(6_000, Crossfade.overlapMs(loose, loose.copy(id = "other"), 6))
    }

    @Test
    fun `short songs overlap less, or not at all`() {
        assertEquals(4_000, Crossfade.overlapMs(song("a", 12), song("b", 200), 10))
        assertEquals(2_500, Crossfade.overlapMs(song("a", 200), song("b", 5), 10))
        assertEquals(0, Crossfade.overlapMs(song("a", 2), song("b", 200), 6))
    }

    @Test
    fun `the loudness stays even`() {
        for (step in 0..10) {
            val (out, into) = Crossfade.levels(step / 10f)
            assertTrue(kotlin.math.abs(out * out + into * into - 1f) < 0.001f)
        }
        assertEquals(1f, Crossfade.levels(0f).first, 0.001f)
        assertEquals(1f, Crossfade.levels(1f).second, 0.001f)
    }
}
