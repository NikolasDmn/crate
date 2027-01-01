package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MonoTest {
    private fun samples(vararg values: Int) = ByteBuffer.allocate(values.size * 2).order(ByteOrder.nativeOrder())
        .apply { values.forEachIndexed { i, value -> putShort(i * 2, value.toShort()) } }

    private fun ByteBuffer.values() = (0 until capacity() / 2).map { getShort(it * 2).toInt() }

    @Test fun bothSidesGetTheirAverage() {
        val sound = samples(100, 300, -32768, -32768, 32767, -32767)
        Mono.fold(sound, 0, sound.capacity(), 2)
        assertEquals(listOf(200, 200, -32768, -32768, 0, 0), sound.values())
    }

    @Test fun oneChannelAndWhatLiesOutsideAreLeftAlone() {
        val sound = samples(1, 3, 5, 7)
        Mono.fold(sound, 0, sound.capacity(), 1)
        assertEquals(listOf(1, 3, 5, 7), sound.values())
        Mono.fold(sound, 4, sound.capacity(), 2)
        assertEquals(listOf(1, 3, 6, 6), sound.values())
    }
}
