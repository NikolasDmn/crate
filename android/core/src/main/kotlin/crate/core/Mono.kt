package crate.core

import java.nio.ByteBuffer

/** Gives every channel the same sound, for one earbud or one ear. */
object Mono {
    /** Averages each frame of 16-bit samples between [from] and [to], in place. */
    fun fold(samples: ByteBuffer, from: Int, to: Int, channels: Int) {
        if (channels < 2) return
        var frame = from
        while (frame + channels * 2 <= to) {
            var sum = 0
            for (channel in 0 until channels) sum += samples.getShort(frame + channel * 2)
            val mean = (sum / channels).toShort()
            for (channel in 0 until channels) samples.putShort(frame + channel * 2, mean)
            frame += channels * 2
        }
    }
}
