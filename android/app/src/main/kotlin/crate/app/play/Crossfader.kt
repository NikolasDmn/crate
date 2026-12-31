package crate.app.play

import android.util.Log
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import crate.core.Crossfade
import kotlinx.coroutines.delay

/**
 * Lets one song run into the next. The queue stays on one player, so everything that
 * shows or steers it works as always. Shortly before a song ends, [player] moves on to
 * the next one, and a second player made by [another] plays out the end of the last.
 *
 * While the setting is off nothing here touches the sound.
 */
class Crossfader(
    private val player: ExoPlayer,
    private val another: () -> ExoPlayer,
    private val seconds: () -> Int,
    private val allowed: () -> Boolean,
    private val volume: () -> Unit,
) : Player.Listener {
    /** How far the incoming song has faded in. The player's volume is multiplied by it. */
    var level = 1f
        private set

    private var tail: ExoPlayer? = null

    /** What [tail] holds: the queue entry, and where in it the overlap begins. */
    private var ready: Pair<String, Long>? = null
    private var fading = false
    private var moving = false
    private var interrupted = false

    /** Runs until cancelled. */
    suspend fun run() {
        player.addListener(this)
        try {
            while (true) delay(step())
        } finally {
            player.removeListener(this)
            tail?.release()
            tail = null
            level = 1f
        }
    }

    /** Does what is due, and says how long until the next look. */
    private suspend fun step(): Long {
        val wanted = seconds()
        if (wanted == 0) {
            tail?.release()
            tail = null
            ready = null
            return LATER_MS
        }
        if (!player.isPlaying || !allowed() || player.repeatMode == Player.REPEAT_MODE_ONE) return drop()
        val item = player.currentMediaItem ?: return drop()
        val entry = item.queueEntry() ?: return drop()
        val following = player.nextMediaItemIndex.takeIf { it >= 0 && it < player.mediaItemCount }
            ?.let { player.getMediaItemAt(it).queueEntry() } ?: return drop()
        val duration = player.duration.takeIf { it > 0 } ?: return drop()
        val overlap = Crossfade.overlapMs(entry.song, following.song, wanted)
        if (overlap == 0L) return drop()
        val speed = player.playbackParameters.speed
        val from = duration - (overlap * speed).toLong()
        val left = ((from - player.currentPosition) / speed).toLong()
        if (left > AHEAD_MS) return drop().coerceAtMost(left - AHEAD_MS)
        // Too late for this one, as after a jump close to the end.
        if (left < -LATE_MS) return drop()
        if (ready != entry.entry to from) {
            if (left <= 0) return drop()
            val tail = tail ?: another().also { tail = it }
            tail.setMediaItem(item, from)
            tail.playbackParameters = player.playbackParameters
            tail.playWhenReady = false
            tail.prepare()
            ready = entry.entry to from
            Log.d(TAG, "ready ${overlap}ms before the end, $left ms from now")
        }
        if (left > 0) return left.coerceIn(1, SOON_MS)
        val tail = tail
        if (tail != null && tail.playbackState == Player.STATE_READY) {
            fade(tail, (overlap - (-left)).coerceAtLeast(1))
        } else {
            Log.d(TAG, "left out: the end of the song was not ready (${tail?.playbackState}, ${tail?.playerError?.errorCodeName})")
        }
        return drop()
    }

    private suspend fun fade(tail: ExoPlayer, length: Long) {
        val loud = player.volume
        fading = true
        interrupted = false
        try {
            level = 0f
            tail.volume = loud
            tail.play()
            moving = true
            player.seekToNextMediaItem()
            moving = false
            var passed = 0L
            while (passed < length && !interrupted && player.playWhenReady &&
                player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
            ) {
                val (out, into) = Crossfade.levels(passed.toFloat() / length)
                tail.volume = loud * out
                level = into
                volume()
                delay(FRAME_MS)
                // The next song may need a moment to start. The fade waits for it.
                if (player.isPlaying) passed += FRAME_MS
            }
            Log.d(TAG, "over after $passed of $length ms, interrupted=$interrupted playing=${player.playWhenReady}")
            if (!interrupted && player.playWhenReady) done++
        } finally {
            fading = false
            moving = false
            level = 1f
            volume()
        }
    }

    private fun drop(): Long {
        if (ready != null) {
            ready = null
            tail?.stop()
            tail?.clearMediaItems()
        }
        return SOON_MS
    }

    // A jump or a skip by the listener ends the overlap at once.
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (fading && !moving && reason == Player.DISCONTINUITY_REASON_SEEK) {
            interrupted = true
        }
    }

    companion object {
        /** Overlaps that ran to their end, for tests. */
        @Volatile
        var done = 0
            private set

        private const val TAG = "Crossfade"
        private const val AHEAD_MS = 6_000L
        private const val LATE_MS = 500L
        private const val SOON_MS = 200L
        private const val LATER_MS = 1_000L
        private const val FRAME_MS = 20L
    }
}
