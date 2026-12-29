package crate.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** When one song may run into the next, and how loud each is while it does. */
object Crossfade {
    /**
     * How long [song] and [next] overlap, when [seconds] is asked for. Zero leaves the join as it is:
     * songs of one album are never mixed, as many run on without a gap, and short ones have no room.
     */
    fun overlapMs(song: Song, next: Song, seconds: Int): Long {
        if (seconds <= 0 || (song.albumId.isNotEmpty() && song.albumId == next.albumId)) return 0
        val wanted = seconds * 1000L
        // A third of the song at most on the way out, half of the next on the way in.
        val room = minOf(wanted, song.durationMs / 3, next.durationMs / 2)
        return if (room >= SHORTEST_MS) room else 0
    }

    /** The volume of the song going out and of the one coming in, [at] 0 to 1 of the way. The loudness stays even. */
    fun levels(at: Float): Pair<Float, Float> {
        val angle = at.coerceIn(0f, 1f) * (PI / 2).toFloat()
        return cos(angle).coerceAtLeast(0f) to sin(angle)
    }

    private const val SHORTEST_MS = 1_000L
}
