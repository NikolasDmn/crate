package crate.app.play

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import crate.app.MainActivity
import crate.app.graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import kotlin.math.pow

/**
 * Owns the player, so music carries on with the screen off or the app closed.
 *
 * The whole queue is handed to one ExoPlayer. It opens the next song early and
 * writes it to the same audio output, which is what makes albums gapless.
 */
class PlaybackService : MediaSessionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val saver = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private lateinit var player: ExoPlayer
    private var session: MediaSession? = null

    private var fade = 1f
    private var heardMs = 0L
    private var counted = false

    override fun onCreate() {
        super.onCreate()
        player = ExoPlayer.Builder(this, Renderers(this))
            .setMediaSourceFactory(DefaultMediaSourceFactory(graph.playbackSource))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        // Shuffling really reorders the queue, so the queue page always shows what comes next.
        player.setShuffleOrder(ShuffleOrder.UnshuffledShuffleOrder(0))
        restore()
        player.addListener(Listener())
        probe?.onPlayer(player)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        session = MediaSession.Builder(this, player)
            .setSessionActivity(open)
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader.Builder(this).setDataSourceFactory(graph.source).build()))
            .setCallback(Requests())
            .build()
        scope.launch { everySecond() }
        scope.launch { SleepTimer.sleep.collectLatest { sleep(it) } }
        scope.launch { graph.settings.choices.collectLatest { setVolume() } }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        save()
        scope.cancel()
        saver.close()
        SleepTimer.off()
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    // --- Remembering the queue ---

    private fun restore() {
        val saved = SavedQueue.load(this)?.takeIf { it.account == graph.accountKey && it.entries.isNotEmpty() } ?: return
        player.repeatMode = saved.repeat
        player.shuffleModeEnabled = saved.shuffle
        player.setMediaItems(
            saved.entries.map { ready(it.song.toMediaItem(it.place, it.from, it.added)) },
            saved.index.coerceIn(saved.entries.indices), saved.positionMs,
        )
    }

    private fun save() {
        val entries = (0 until player.mediaItemCount).mapNotNull { player.getMediaItemAt(it).queueEntry() }
        val queue = if (entries.isEmpty()) null else SavedQueue(
            graph.accountKey, entries.map { SavedQueue.Entry(it.song, it.place, it.from, it.added) },
            player.currentMediaItemIndex, player.currentPosition, player.shuffleModeEnabled, player.repeatMode,
        )
        val context = applicationContext
        saver.executor.execute { runCatching { SavedQueue.save(context, queue) } }
    }

    // --- Every second while playing: count the play, now and then save the position ---

    private suspend fun everySecond() {
        var ticks = 0
        var before = SystemClock.elapsedRealtime()
        while (true) {
            delay(1_000)
            val now = SystemClock.elapsedRealtime()
            val passed = now - before
            before = now
            if (!player.isPlaying) continue
            heardMs += passed
            if (++ticks % 15 == 0) save()
            val length = player.duration
            // Half the song, or four minutes of a long one.
            if (!counted && length > 0 && heardMs >= minOf(length / 2, 240_000)) {
                counted = true
                player.currentMediaItem?.queueEntry()?.let { entry ->
                    graph.store.value?.addPlay(entry.song.id)
                    graph.sync.soon()
                }
            }
        }
    }

    private inner class Listener : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            heardMs = 0
            counted = false
            setVolume()
            save()
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                setVolume()
                save()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) save()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) SleepTimer.off()
        }

        // Not from inside this callback: other listeners would then hear of each step only
        // after the last one, and the session stops the app over a queue that doesn't match.
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            scope.launch(Dispatchers.Main) { if (player.shuffleModeEnabled == shuffleModeEnabled) reorder(shuffleModeEnabled) }
        }
    }

    /** Shuffles everything around the playing song, or puts it back in order, without touching what is playing. */
    private fun reorder(shuffle: Boolean) {
        val count = player.mediaItemCount
        if (count < 2) return
        val at = player.currentMediaItemIndex
        val items = List(count) { player.getMediaItemAt(it) }
        val others = items.filterIndexed { i, _ -> i != at }
        val (before, after) = if (shuffle) {
            emptyList<MediaItem>() to others.shuffled()
        } else {
            val places = items.map { it.queueEntry()?.place ?: 0.0 }
            if (places.zipWithNext().all { (a, b) -> a <= b }) return
            val place = places[at]
            others.sortedBy { it.queueEntry()?.place ?: 0.0 }.partition { (it.queueEntry()?.place ?: 0.0) < place }
        }
        player.removeMediaItems(at + 1, count)
        player.removeMediaItems(0, at)
        player.addMediaItems(0, before)
        player.addMediaItems(after)
    }

    // --- Volume ---

    private fun setVolume() {
        val entry = player.currentMediaItem?.queueEntry()
        val gain = if (entry == null || !graph.settings.choices.value.evenVolume) 0f else {
            // An album keeps its own quiet and loud songs; a mix gets every song at the same level.
            val index = player.currentMediaItemIndex
            val album = listOf(index - 1, index + 1).any { i ->
                i in 0 until player.mediaItemCount && player.getMediaItemAt(i).queueEntry()?.song?.let {
                    it.albumId == entry.song.albumId && kotlin.math.abs(it.track - entry.song.track) <= 1
                } == true
            }
            (if (album) entry.song.albumGain ?: entry.song.trackGain else entry.song.trackGain ?: entry.song.albumGain) ?: 0f
        }
        // Songs are only ever turned down: turning up could clip.
        player.volume = 10f.pow(gain / 20f).coerceIn(0.05f, 1f) * fade
    }

    // --- Sleep timer ---

    private suspend fun sleep(sleep: Sleep?) {
        fade = 1f
        setVolume()
        player.pauseAtEndOfMediaItems = sleep == Sleep.EndOfSong
        if (sleep !is Sleep.At) return
        delay((sleep.time - System.currentTimeMillis() - FADE_MS).coerceAtLeast(0))
        repeat(FADE_STEPS) { step ->
            fade = 1f - (step + 1f) / FADE_STEPS
            setVolume()
            delay(FADE_MS / FADE_STEPS)
        }
        player.pause()
        SleepTimer.off() // starts this function again, which restores the volume
    }

    private fun ready(item: MediaItem): MediaItem =
        item.buildUpon().setUri(songUri(item.mediaId)).setCustomCacheKey(graph.downloads.key(item.mediaId)).build()

    /** Controllers send songs by id. Their addresses are rebuilt here, never taken from the caller. */
    private inner class Requests : MediaSession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(mediaItems.map { ready(it) }.toMutableList())
    }

    private class Renderers(context: Context) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, floatOutput: Boolean, playbackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context).setAudioProcessors(probe?.processors ?: emptyArray()).build()
    }

    /** Lets a test listen in on the player and on the exact samples sent to the audio output. */
    interface Probe {
        val processors: Array<AudioProcessor>
        fun onPlayer(player: ExoPlayer)
    }

    companion object {
        private const val FADE_MS = 12_000L
        private const val FADE_STEPS = 24

        @VisibleForTesting
        @Volatile
        var probe: Probe? = null
    }
}
