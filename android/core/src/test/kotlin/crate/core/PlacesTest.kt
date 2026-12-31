package crate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PlacesTest {
    private val long = 900_000L
    private val hour = 3_600_000L

    private fun note(places: Map<String, Long>, position: Long, duration: Long = hour, key: String = "mix") =
        Places.note(places, key, position, duration, long)

    @Test fun `a long one keeps its place`() {
        assertEquals(mapOf("mix" to 600_000L), note(emptyMap(), 600_000))
        assertEquals(mapOf("mix" to 700_000L), note(mapOf("mix" to 600_000L), 700_000))
    }

    @Test fun `a song does not`() {
        val none = emptyMap<String, Long>()
        assertSame(none, note(none, 100_000, duration = 240_000))
    }

    @Test fun `looking in at the start keeps the old place, finishing drops it`() {
        val places = mapOf("mix" to 600_000L)
        assertEquals(places, note(places, 10_000))
        assertEquals(emptyMap<String, Long>(), note(places, hour - 10_000))
    }

    @Test fun `only so many are kept, the latest`() {
        var places = emptyMap<String, Long>()
        repeat(60) { places = note(places, 100_000, key = "mix $it") }
        places = note(places, 200_000, key = "mix 15")
        assertEquals(50, places.size)
        assertEquals("mix 15", places.keys.last())
        assertEquals(null, places["mix 9"])
    }
}
