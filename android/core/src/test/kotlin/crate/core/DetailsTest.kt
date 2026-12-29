package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneOffset

class DetailsTest {
    private val catalog = Catalog(listOf(Album("a", "Alpha", "Ada", 1999)), emptyList(), emptyList())

    @Test fun saysWhatIsKnown() {
        val song = Song(
            "1", "One", "Ada", "a", "Alpha", "Ada", disc = 2, track = 3, durationMs = 200_000, format = "flac",
            sizeBytes = 25_000_000, plays = 1, playedAt = 86_400_000, trackGain = -6.25f,
        )
        assertEquals(
            listOf(
                "Format" to "FLAC", "Bit rate" to "1000 kbps on average", "Size" to "25.0 MB", "Album" to "Alpha",
                "Released" to "1999", "Track" to "3, disc 2", "Played" to "Once", "Last played" to "2 Jan 1970",
                "Volume correction" to "−6.3 dB",
            ),
            catalog.details(song, ZoneOffset.UTC),
        )
    }

    @Test fun leavesOutWhatIsNot() {
        assertEquals(listOf("Played" to "Never"), catalog.details(Song("2", "Two", "Ada", "x", "", "Ada"), ZoneOffset.UTC))
    }
}
