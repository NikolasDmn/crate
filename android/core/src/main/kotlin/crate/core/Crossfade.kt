package crate.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** When one song may run into the next, and how loud each is while it does. */
object Crossfade {
    /**
     * How long [song] and [next] overlap, when [seconds] is asked for. Zero leaves the join as it is:
     * songs of one album are never mixed, as many run on without a gap (crate's loose songs are), and short ones
     * have no room.
     */
    fun overlapMs(song: Song, next: Song, seconds: Int): Long {
        if (seconds <= 0 || (!song.loose && song.albumId.isNotEmpty() && song.albumId == next.albumId)) return 0
        val wanted = seconds * 1000L
        // A third of the song at most on the way out, half of the next on the way in.
        val room = minOf(wanted, song.durationMs / 3, next.durationMs / 2)
        return if (room >= SHORTEST_MS) room else 0
    }

    /** Asked for in place of a number of seconds: each join is fitted to its two songs. */
    const val SMART = -1

    /**
     * How one song goes into the next: they run together for [overlapMs], and the silence at the end
     * of the first ([skipEndMs]) and at the start of the second ([skipStartMs]) is passed over.
     */
    data class Join(val overlapMs: Long, val skipEndMs: Long = 0, val skipStartMs: Long = 0)

    /**
     * Fits the join to the two songs, from the shape of each. A song that fades away is met over the
     * length of its fade; one that stops dead gets only a short overlap. A song whose shape is not
     * known is treated plainly. Null where the join is left alone, for the same reasons as [overlapMs].
     */
    fun smart(song: Song, next: Song, out: Waveform?, into: Waveform?): Join? {
        if (overlapMs(song, next, LONGEST_SECONDS) == 0L) return null
        var skipEnd = 0L
        var skipStart = 0L
        var fading = 0L
        var opening = 0L
        if (out != null) {
            val bar = song.durationMs.toDouble() / out.bars.size
            val silent = out.bars.reversed().takeWhile { it < SILENT }.size
            val quiet = out.bars.reversed().drop(silent).takeWhile { it < QUIET }.size
            skipEnd = (silent * bar).toLong().coerceAtMost(minOf(MOST_SKIPPED_MS, song.durationMs / 4))
            fading = (quiet * bar).toLong()
        }
        if (into != null) {
            val bar = next.durationMs.toDouble() / into.bars.size
            val silent = into.bars.takeWhile { it < SILENT }.size
            val quiet = into.bars.drop(silent).takeWhile { it < QUIET }.size
            // A bar is kept, so that a soft first note is not cut into.
            skipStart = ((silent - 1).coerceAtLeast(0) * bar).toLong().coerceAtMost(minOf(MOST_SKIPPED_MS, next.durationMs / 4))
            opening = (quiet * bar).toLong()
        }
        val wanted = when {
            out == null -> PLAIN_MS
            fading >= NOTICEABLE_MS -> fading.coerceAtMost(LONGEST_SECONDS * 1000L)
            opening >= NOTICEABLE_MS -> opening.coerceAtMost(PLAIN_MS)
            else -> ABRUPT_MS
        }
        val overlap = minOf(wanted, (song.durationMs - skipEnd) / 3, (next.durationMs - skipStart) / 2)
        return if (overlap >= SHORTEST_MS) Join(overlap, skipEnd, skipStart) else null
    }

    /** The volume of the song going out and of the one coming in, [at] 0 to 1 of the way. The loudness stays even. */
    fun levels(at: Float): Pair<Float, Float> {
        val angle = at.coerceIn(0f, 1f) * (PI / 2).toFloat()
        return cos(angle).coerceAtLeast(0f) to sin(angle)
    }

    private const val SHORTEST_MS = 1_000L
    private const val LONGEST_SECONDS = 10
    private const val PLAIN_MS = 4_000L
    private const val ABRUPT_MS = 1_500L
    private const val NOTICEABLE_MS = 2_000L
    private const val MOST_SKIPPED_MS = 15_000L
    // Heights in a waveform, where the loudest part of the song is 1.
    private const val SILENT = 0.005f
    private const val QUIET = 0.3f
}
