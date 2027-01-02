package crate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

class LoudnessMeterTest {
    private fun LoudnessMeter.tone(rate: Int, seconds: Int, level: Double, left: Boolean = true, right: Boolean = true) = apply {
        repeat(rate * seconds) {
            val value = level * sin(2 * PI * 997 * it / rate)
            add(if (left) value else 0.0)
            add(if (right) value else 0.0)
        }
    }

    // The standard's own example: this tone in one channel reads -3.01.
    @Test fun `a full tone in one channel reads as the standard says`() {
        for (rate in listOf(44_100, 48_000, 96_000))
            assertEquals(-3.01f, LoudnessMeter(rate, 2).tone(rate, 5, 1.0, right = false).lufs()!!, 0.05f)
    }

    @Test fun `half as strong is six decibels less, and both channels are three more`() {
        assertEquals(-6.03f, LoudnessMeter(48_000, 2).tone(48_000, 5, 0.5).lufs()!!, 0.05f)
    }

    @Test fun `a long quiet part does not make the song count as quiet`() {
        val meter = LoudnessMeter(48_000, 2).tone(48_000, 20, 0.5).tone(48_000, 20, 0.005)
        assertEquals(-6.03f, meter.lufs()!!, 0.15f)
    }

    // Measured with ffmpeg's ebur128 filter.
    @Test fun `noise reads the same as in ffmpeg`() {
        val chance = Random(7)
        val meter = LoudnessMeter(44_100, 2)
        repeat(44_100 * 10 * 2) { meter.add(chance.nextGaussian() * 0.1) }
        assertEquals(FFMPEG_NOISE, meter.lufs()!!, 0.1f)
    }

    @Test fun `silence and next to nothing have no loudness`() {
        assertNull(LoudnessMeter(48_000, 2).tone(48_000, 5, 0.0).lufs())
        assertNull(LoudnessMeter(48_000, 2).lufs())
    }

    private companion object {
        const val FFMPEG_NOISE = -13.9f
    }
}
