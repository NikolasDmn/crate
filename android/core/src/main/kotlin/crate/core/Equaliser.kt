package crate.core

import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** How the sound is shaped for one output. */
@Serializable
data class Tone(
    val on: Boolean = false,
    /** Decibels for each of [Equaliser.BANDS]. */
    val bands: List<Float> = FLAT,
) {
    /** What reaches the filters: nothing at all while it is off. */
    val heard get() = if (on && bands.size == FLAT.size) bands else FLAT

    companion object {
        val FLAT = List(10) { 0f }
        val PRESETS = linkedMapOf(
            "Flat" to FLAT,
            "More bass" to listOf(6f, 5.5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f),
            "Less bass" to listOf(-8f, -6f, -4f, -2f, 0f, 0f, 0f, 0f, 0f, 0f),
            "More treble" to listOf(0f, 0f, 0f, 0f, 0f, 0f, 1.5f, 3f, 4.5f, 5f),
            "Softer treble" to listOf(0f, 0f, 0f, 0f, 0f, 0f, -1f, -2.5f, -4f, -5f),
            "Voices" to listOf(-4f, -3f, -1.5f, 0f, 1.5f, 3f, 3.5f, 2.5f, 0f, -1f),
            "Quiet listening" to listOf(6f, 5f, 3f, 1f, 0f, 0f, 0f, 1f, 3f, 4f),
            "Small speaker" to listOf(-10f, -6f, 2f, 3.5f, 2f, 0f, 0f, 1f, 2f, 1f),
        )
    }
}

/**
 * Ten bands, an octave apart, on 16-bit sound. While every band is at zero the sound goes through
 * untouched, byte for byte. Boosting turns the whole down by as much as the loudest boost, so nothing clips.
 */
class Equaliser(private val rate: Int, private val channels: Int) {
    private var target = Tone.FLAT.toFloatArray()
    private val now = FloatArray(BANDS.size)
    private var filters = design(now)
    private var volume = 1.0
    private val memory = DoubleArray(BANDS.size * channels * 2)

    /** Takes effect over the next moments, so moving a slider doesn't crackle. */
    @Synchronized
    fun set(bands: List<Float>) {
        target = FloatArray(BANDS.size) { bands.getOrElse(it) { 0f }.coerceIn(-RANGE, RANGE) }
    }

    /** Forgets the sound so far, after a jump. */
    @Synchronized
    fun clear() = memory.fill(0.0)

    /** Moves whole frames from [from] to [to]. Both must be in the machine's own byte order. */
    @Synchronized
    fun process(from: ByteBuffer, to: ByteBuffer) {
        while (from.remaining() >= channels * 2) {
            if (!now.contentEquals(target)) {
                for (i in now.indices) now[i] += (target[i] - now[i]).coerceIn(-STEP, STEP)
                filters = design(now)
                volume = 10.0.pow(-boost(filters, rate) / 20)
            }
            if (now.all { it == 0f }) {
                if (now.contentEquals(target)) {
                    memory.fill(0.0)
                    to.put(from)
                    return
                }
            }
            repeat(minOf(BLOCK, from.remaining() / (channels * 2))) {
                for (channel in 0 until channels) {
                    var value = from.getShort().toDouble() * volume
                    for (f in filters.indices) {
                        val filter = filters[f] ?: continue
                        val at = (f * channels + channel) * 2
                        val out = filter.b0 * value + memory[at]
                        memory[at] = filter.b1 * value - filter.a1 * out + memory[at + 1]
                        memory[at + 1] = filter.b2 * value - filter.a2 * out
                        value = out
                    }
                    to.putShort(value.roundToInt().coerceIn(-32768, 32767).toShort())
                }
            }
        }
    }

    private class Filter(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        /** In decibels, at [w] radians for each sample. */
        fun gain(w: Double): Double {
            fun size(x0: Double, x1: Double, x2: Double): Double {
                val re = x0 + x1 * cos(w) + x2 * cos(2 * w)
                val im = x1 * sin(w) + x2 * sin(2 * w)
                return re * re + im * im
            }
            return 10 * log10(size(b0, b1, b2) / size(1.0, a1, a2))
        }
    }

    // Peaking filters from Robert Bristow-Johnson's cookbook. Null where a band does nothing.
    private fun design(bands: FloatArray): Array<Filter?> = Array(BANDS.size) { i ->
        if (abs(bands[i]) < 0.01f || BANDS[i] >= rate * 0.45) return@Array null
        val a = 10.0.pow(bands[i] / 40.0)
        val w = 2 * PI * BANDS[i] / rate
        val alpha = sin(w) / (2 * sqrt(2.0))
        val a0 = 1 + alpha / a
        Filter((1 + alpha * a) / a0, -2 * cos(w) / a0, (1 - alpha * a) / a0, -2 * cos(w) / a0, (1 - alpha / a) / a0)
    }

    companion object {
        val BANDS = listOf(31, 62, 125, 250, 500, 1_000, 2_000, 4_000, 8_000, 16_000)
        const val RANGE = 12f
        private const val BLOCK = 256
        private const val STEP = 0.5f

        // The most any pitch is turned up, neighbouring bands added together.
        private fun boost(filters: Array<Filter?>, rate: Int): Double {
            var most = 0.0
            var pitch = 20.0
            while (pitch < minOf(20_000.0, rate / 2.0)) {
                most = maxOf(most, filters.sumOf { it?.gain(2 * PI * pitch / rate) ?: 0.0 })
                pitch *= 1.12
            }
            return most
        }
    }
}
