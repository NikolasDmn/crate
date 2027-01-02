package crate.app.play

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import crate.app.graph
import crate.core.Song
import crate.core.isVideo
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

    /**
     * What was measured on the phone, for songs that came without a loudness: most of all those from YouTube.
     * By song, or by album for one played in order. All of that gets the level of the song measured first,
     * so its songs stay as loud to each other as they were made.
     */
    private val measured = HashMap<String, Float>()

    /** How much of the measured level applies. Less than all of it only when that was known after the song began. */
    private var share = 1f
    private var gliding: Job? = null

    fun set() {
        val player = player()
        val entry = player.currentMediaItem?.queueEntry()
        val choices = graph.settings.choices.value
        val gain = if (entry == null || !choices.evenVolume) 0f else {
            // An album keeps its own quiet and loud songs; a mix gets every song at the same level.
            val album = inAlbum(player, player.currentMediaItemIndex)
            val own = if (album) entry.song.albumGain ?: entry.song.trackGain else entry.song.trackGain ?: entry.song.albumGain
            if (entry.song.tagged) own ?: 0f else (measured[name(entry.song, album)] ?: 0f) * share
        }
        // Songs are only ever turned down: turning up could clip.
        val level = if (entry != null && choices.evenVolume) choices.level else 0
        phone.volume = 10f.pow((gain + level) / 20f).coerceIn(0.05f, 1f) * fade * rise * crossfade()
    }

    /** The song's neighbours in the queue are also its neighbours on the album. */
    private fun inAlbum(player: Player, index: Int): Boolean {
        val song = player.getMediaItemAt(index).queueEntry()?.song ?: return false
        return !song.loose && !song.isVideo && listOf(index - 1, index + 1).any { i ->
            i in 0 until player.mediaItemCount && player.getMediaItemAt(i).queueEntry()?.song?.let {
                it.albumId == song.albumId && abs(it.track - song.track) <= 1
            } == true
        }
    }

    private fun name(song: Song, album: Boolean) = if (album) "album ${song.albumId}" else song.id

    // Some servers say 0 when they don't know.
    private val Song.tagged get() = (trackGain ?: 0f) != 0f || (albumGain ?: 0f) != 0f

    /** Measures the playing song and the next, where they don't say how loud they are. Runs until cancelled. */
    suspend fun measure() {
        while (true) {
            val player = player()
            if (player === phone && phone.isPlaying && graph.settings.choices.value.evenVolume) {
                listOf(phone.currentMediaItemIndex, phone.nextMediaItemIndex).distinct().forEach { index ->
                    // The queue can have changed during the one before.
                    if (index == C.INDEX_UNSET || index >= phone.mediaItemCount) return@forEach
                    val song = phone.getMediaItemAt(index).queueEntry()?.song ?: return@forEach
                    if (song.tagged || name(song, inAlbum(phone, index)) in measured || song.durationMs > LONGEST_MS) return@forEach
                    val name = name(song, inAlbum(phone, index))
                    val gain = graph.waveforms.gainOf(song) ?: return@forEach
                    measured[name] = gain
                    val now = phone.currentMediaItem?.queueEntry()?.song ?: return@forEach
                    if (name(now, inAlbum(phone, phone.currentMediaItemIndex)) == name) glide()
                }
            }
            delay(LOOK_MS)
        }
    }

    /** The playing song turned out louder than the others. It goes down slowly enough not to be noticed as a jump. */
    private fun glide() {
        gliding?.cancel()
        share = 0f
        gliding = scope.launch {
            repeat(GLIDE_STEPS) { step ->
                delay(GLIDE_MS / GLIDE_STEPS)
                share = (step + 1f) / GLIDE_STEPS
                set()
            }
        }
    }

    /** Another song plays, with its level known from the start or not at all. */
    fun songChanged() {
        gliding?.cancel()
        share = 1f
        set()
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
        private const val GLIDE_MS = 4_000L
        private const val GLIDE_STEPS = 80
        private const val LOOK_MS = 2_000L
        private const val LONGEST_MS = 20 * 60_000L
        private const val RISE_MS = 300L
        private const val RISE_STEPS = 10
    }
}
