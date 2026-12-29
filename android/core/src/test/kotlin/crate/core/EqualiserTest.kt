package crate.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random

class EqualiserTest {
    private val rate = 44_100

    private fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.nativeOrder())

    private fun Equaliser.run(sound: ShortArray, block: Int = 4_608): ShortArray {
        val from = buffer(sound.size * 2).apply { asShortBuffer().put(sound) }
        val to = buffer(sound.size * 2)
        while (from.hasRemaining()) {
            val end = from.limit()
            from.limit(minOf(end, from.position() + block))
            process(from, to)
            from.limit(end)
        }
        to.flip()
        return ShortArray(sound.size).also { to.asShortBuffer().get(it) }
    }

    /** Left is a sine, right is silent. */
    private fun sine(pitch: Int, size: Double) = ShortArray(rate * 2) { if (it % 2 == 1) 0 else (size * 32767 * sin(2 * PI * pitch * (it / 2) / rate)).toInt().toShort() }

    /** The change in loudness of a pitch, once it has settled. */
    private fun change(bands: List<Float>, pitch: Int): Double {
        val sound = sine(pitch, 0.5)
        val out = Equaliser(rate, 2).apply { set(bands) }.run(sound)
        fun loud(of: ShortArray) = (rate until rate * 2 step 2).sumOf { of[it] * of[it].toDouble() }
        assertTrue("the silent side stays silent", (1 until out.size step 2).all { out[it].toInt() == 0 })
        return 10 * log10(loud(out) / loud(sound))
    }

    @Test fun `flat is the same sound, bit for bit`() {
        val sound = Random(1).let { r -> ShortArray(40_000) { r.nextInt(-32768, 32768).toShort() } }
        assertArrayEquals(sound, Equaliser(rate, 2).run(sound))
        assertArrayEquals(sound, Equaliser(rate, 2).apply { set(Tone(on = false, bands = List(10) { 6f }).heard) }.run(sound))
        // And again after it was on for a while.
        val used = Equaliser(rate, 2)
        used.set(Tone.PRESETS.getValue("More bass"))
        used.run(sound)
        used.set(Tone.FLAT)
        used.run(sound)
        assertArrayEquals(sound, used.run(sound))
    }

    @Test fun `a cut band is quieter by that much and far away nothing changes`() {
        val cut = List(10) { if (it == 5) -6f else 0f }
        assertEquals(-6.0, change(cut, 1_000), 0.1)
        assertEquals(0.0, change(cut, 60), 0.1)
        assertEquals(0.0, change(cut, 12_000), 0.1)
    }

    @Test fun `a boost keeps its place above the rest without going over the top`() {
        val more = List(10) { if (it == 1) 9f else 0f }
        assertEquals(0.0, change(more, 62), 0.2)
        assertEquals(-9.0, change(more, 5_000), 0.2)
        for (bands in Tone.PRESETS.values) for (pitch in listOf(31, 62, 90, 1_000, 8_000)) {
            val loudest = Equaliser(rate, 2).apply { set(bands) }.run(sine(pitch, 0.999)).drop(rate).maxOf { abs(it.toInt()) }
            assertTrue("$bands at $pitch Hz reached $loudest", loudest < 32_767)
        }
    }

    @Test fun `every sample arrives at any rate and with any number of channels`() {
        for ((hz, sides) in listOf(8_000 to 1, 22_050 to 2, 96_000 to 6)) {
            val sound = ShortArray(sides * 5_000) { (it % 300 * 20).toShort() }
            val equaliser = Equaliser(hz, sides).apply { set(List(10) { 12f }) }
            assertEquals(sound.size, equaliser.run(sound, sides * 2 * 77).size)
        }
    }
}
