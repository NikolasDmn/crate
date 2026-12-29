package crate.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveformTest {
    private fun song(loudness: (Int) -> Double) = Waveform.Builder(24_000).apply {
        repeat(480) { block -> loudness(block).let { add(block * 50L, it * it * 100, 100) } }
    }.build()

    @Test fun `a quiet first half is lower than a loud second one`() {
        val bars = song { if (it < 240) 0.1 else 0.8 }.bars
        assertEquals(Waveform.BARS, bars.size)
        assertEquals(1f, bars.last(), 0.001f)
        assertTrue(bars[119] < 0.2f && bars[120] == 1f)
    }

    @Test fun `silence is flat and does not blow up`() {
        assertTrue(song { 0.0 }.bars.all { it == 0f })
        assertTrue(Waveform.Builder(0).build().bars.all { it == 0f })
    }

    @Test fun `fewer bars keep the loudest part, and more bars still fill the width`() {
        val wave = Waveform(FloatArray(Waveform.BARS) { if (it == 50) 1f else 0.25f })
        assertEquals(1, wave.fit(60).count { it == 1f })
        assertEquals(500, wave.fit(500).size)
    }

    @Test fun `it survives being saved`() {
        val wave = song { it / 480.0 }
        assertArrayEquals(wave.bars, Waveform.of(wave.toBytes())!!.bars, 0.003f)
        assertEquals(null, Waveform.of(ByteArray(3)))
    }
}
