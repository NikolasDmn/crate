package crate.core

/** Where long recordings, such as mixes and live sets, were left, so they go on from there. */
object Places {
    /**
     * [places] after [key] was seen at [position]. Only songs of [long] or more have one.
     * Near the start the old place is kept, so that looking in briefly doesn't lose it; near the end it is done with.
     * The least lately left are dropped first.
     */
    fun note(places: Map<String, Long>, key: String, position: Long, duration: Long, long: Long): Map<String, Long> {
        if (duration < long) return places
        // 45 seconds of a quarter of an hour.
        val edge = long / 20
        return when {
            position < edge -> places
            position > duration - edge -> places - key
            places[key] == position -> places
            else -> (places - key + (key to position)).entries.toList().takeLast(KEPT).associate { it.toPair() }
        }
    }

    private const val KEPT = 50
}
