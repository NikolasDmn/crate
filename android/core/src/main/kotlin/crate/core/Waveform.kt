package crate.core

import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** How loud a song is along its length: [bars] from 0 to 1, evenly spread over the whole song. */
class Waveform(val bars: FloatArray) {
    /** The same shape in [count] bars, each as high as the loudest part it stands for. */
    fun fit(count: Int): FloatArray = FloatArray(count) { i ->
        val from = i * bars.size / count
        val to = maxOf(from + 1, (i + 1) * bars.size / count)
        (from until to).maxOf { bars[it] }
    }

    fun toBytes() = ByteArray(bars.size) { (bars[it] * 255).roundToInt().toByte() }

    /** Takes the sound in order, a block at a time. */
    class Builder(private val durationMs: Long) {
        private val sums = DoubleArray(BARS)
        private val counts = LongArray(BARS)

        /** [square] is the sum of [count] samples, squared, each from -1 to 1. */
        fun add(atMs: Long, square: Double, count: Int) {
            val bar = (atMs * BARS / durationMs.coerceAtLeast(1)).toInt().coerceIn(0, BARS - 1)
            sums[bar] += square
            counts[bar] += count.toLong()
        }

        fun build(): Waveform {
            val loud = DoubleArray(BARS)
            for (i in loud.indices) loud[i] = if (counts[i] > 0) sqrt(sums[i] / counts[i]) else if (i > 0) loud[i - 1] else 0.0
            val top = loud.max()
            // Modern records are loud all the way through. The curve makes what differences there are easier to see.
            return Waveform(FloatArray(BARS) { if (top < SILENCE) 0f else (loud[it] / top).pow(1.4).toFloat() })
        }
    }

    companion object {
        const val BARS = 240
        private const val SILENCE = 0.0001

        fun of(bytes: ByteArray): Waveform? =
            if (bytes.size != BARS) null else Waveform(FloatArray(BARS) { (bytes[it].toInt() and 0xff) / 255f })
    }
}
