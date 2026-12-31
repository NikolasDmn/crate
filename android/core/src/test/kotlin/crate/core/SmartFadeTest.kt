package crate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmartFadeTest {
    private fun song(id: String, album: String = id, seconds: Long = 240) =
        Song(id, id, "a", album, album, "a", durationMs = seconds * 1000)

    /** One bar a second on a song of 240 seconds. */
    private fun shape(start: List<Float> = emptyList(), end: List<Float> = emptyList()) =
        Waveform((start + List(Waveform.BARS - start.size - end.size) { 1f } + end).toFloatArray())

    private val loud = shape()

    @Test
    fun aFadingEndIsMetOverItsLength() {
        val join = Crossfade.smart(song("1"), song("2"), shape(end = List(6) { 0.1f }), loud)!!
        assertEquals(Crossfade.Join(6_000), join)
    }

    @Test
    fun aDeadStopGetsAShortOverlap() {
        assertEquals(Crossfade.Join(1_500), Crossfade.smart(song("1"), song("2"), loud, loud))
    }

    @Test
    fun silenceAtEitherEndIsPassedOver() {
        val join = Crossfade.smart(song("1"), song("2"), shape(end = List(8) { 0f }), shape(start = List(5) { 0f }))!!
        assertEquals(8_000, join.skipEndMs)
        assertEquals(4_000, join.skipStartMs)
    }

    @Test
    fun aQuietOpeningGivesMoreRoom() {
        assertEquals(3_000, Crossfade.smart(song("1"), song("2"), loud, shape(start = List(3) { 0.1f }))!!.overlapMs)
    }

    @Test
    fun anUnknownShapeIsPlain() {
        assertEquals(Crossfade.Join(4_000), Crossfade.smart(song("1"), song("2"), null, null))
    }

    @Test
    fun anAlbumIsLeftAlone() {
        assertNull(Crossfade.smart(song("1", "x"), song("2", "x"), loud, loud))
    }
}
