package crate.core

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/**
 * How loud a song is as a whole, in LUFS, measured the way ITU-R BS.1770 asks for and loudness tags are made.
 * Takes the sound in order, sample by sample, the channels one after another.
 */
class LoudnessMeter(rate: Int, private val channels: Int) {
    private val step = (rate / 10).coerceAtLeast(1) // a tenth of a second
    private val ears = Array(channels) { Ear(rate) }

    // With six channels the fourth is the bass, which doesn't count, and the last two are behind the listener.
    private val weights = DoubleArray(channels) { if (channels != 6 || it < 3) 1.0 else if (it == 3) 0.0 else 1.41 }
    private var channel = 0
    private var frames = 0
    private var sum = 0.0
    private val tenths = ArrayList<Double>()

    /** [value] is from -1 to 1. */
    fun add(value: Double) {
        val heard = ears[channel].hear(value)
        sum += weights[channel] * heard * heard
        if (++channel < channels) return
        channel = 0
        if (++frames < step) return
        tenths += sum / step
        sum = 0.0
        frames = 0
    }

    /** Null for silence, and for less than half a second. */
    fun lufs(): Float? {
        val blocks = (0..tenths.size - 4).map { (tenths[it] + tenths[it + 1] + tenths[it + 2] + tenths[it + 3]) / 4 }
        val sound = blocks.filter { loudness(it) > -70 }
        if (sound.isEmpty()) return null
        // Quiet passages don't make the rest of a song any less loud.
        val gate = loudness(sound.average()) - 10
        return loudness(sound.filter { loudness(it) > gate }.average()).toFloat()
    }

    private fun loudness(power: Double) = -0.691 + 10 * log10(power)

    /** Hears high notes a little louder and the lowest hardly at all, as people do. */
    private class Ear(rate: Int) {
        private val high = tan(PI * 1681.974450955533 / rate).let { k ->
            val q = 0.7071752369554196
            val top = 10.0.pow(3.999843853973347 / 20)
            val mid = top.pow(0.4996667741545416)
            val a0 = 1 + k / q + k * k
            Filter((top + mid * k / q + k * k) / a0, 2 * (k * k - top) / a0, (top - mid * k / q + k * k) / a0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
        }
        private val low = tan(PI * 38.13547087602444 / rate).let { k ->
            val q = 0.5003270373238773
            val a0 = 1 + k / q + k * k
            Filter(1.0, -2.0, 1.0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
        }

        fun hear(value: Double) = low.pass(high.pass(value))
    }

    private class Filter(private val b0: Double, private val b1: Double, private val b2: Double, private val a1: Double, private val a2: Double) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun pass(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    companion object {
        /** What loudness tags bring every song to. */
        const val TARGET = -18f
    }
}
