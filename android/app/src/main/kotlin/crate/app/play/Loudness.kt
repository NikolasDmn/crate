package crate.app.play

import android.content.Context
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import crate.app.graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.pow

/** How loud the phone's player is: the song's own level, the sleep timer, a soft start and [crossfade] together. */
class Loudness(
    context: Context,
    private val scope: CoroutineScope,
    private val phone: ExoPlayer,
    private val player: () -> Player,
    private val crossfade: () -> Float,
) {
    private val graph = context.graph
    private var fade = 1f

    /** Comes up from nothing when a paused song goes on. */
    private var rise = 1f
    private var rising: Job? = null

    fun set() {
        val player = player()
        val entry = player.currentMediaItem?.queueEntry()
        val choices = graph.settings.choices.value
        val gain = if (entry == null || !choices.evenVolume) 0f else {
            // An album keeps its own quiet and loud songs; a mix gets every song at the same level.
            val index = player.currentMediaItemIndex
            val album = !entry.song.loose && listOf(index - 1, index + 1).any { i ->
                i in 0 until player.mediaItemCount && player.getMediaItemAt(i).queueEntry()?.song?.let {
                    it.albumId == entry.song.albumId && abs(it.track - entry.song.track) <= 1
                } == true
            }
            (if (album) entry.song.albumGain ?: entry.song.trackGain else entry.song.trackGain ?: entry.song.albumGain) ?: 0f
        }
        // Songs are only ever turned down: turning up could clip.
        val level = if (entry != null && choices.evenVolume) choices.level else 0
        phone.volume = 10f.pow((gain + level) / 20f).coerceIn(0.05f, 1f) * fade * rise * crossfade()
    }

    fun comeUp() {
        rising?.cancel()
        rise = 0f
        set()
        PlaybackService.softStarts++
        rising = scope.launch {
            repeat(RISE_STEPS) { step ->
                delay(RISE_MS / RISE_STEPS)
                rise = (step + 1f) / RISE_STEPS
                set()
            }
        }
    }

    /** Down to nothing within [FADE_MS]. It stays there until [back]. */
    suspend fun fadeOut() = repeat(FADE_STEPS) { step ->
        fade = 1f - (step + 1f) / FADE_STEPS
        set()
        delay(FADE_MS / FADE_STEPS)
    }

    fun back() {
        fade = 1f
        set()
    }

    companion object {
        const val FADE_MS = 12_000L
        private const val FADE_STEPS = 24
        private const val RISE_MS = 300L
        private const val RISE_STEPS = 10
    }
}
