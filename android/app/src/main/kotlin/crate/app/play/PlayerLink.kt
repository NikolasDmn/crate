package crate.app.play

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import crate.app.graph
import crate.core.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NowPlaying(
    val songId: String,
    val metadata: MediaMetadata,
    val isPlaying: Boolean,
    val isLoading: Boolean,
    val durationMs: Long,
    val shuffle: Boolean,
    val repeat: Boolean,
    val next: MediaMetadata?,
)

/** The interface's end of the connection to [PlaybackService]. */
class PlayerLink(private val context: Context) {
    private var pending: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val waiting = mutableListOf<(MediaController) -> Unit>()

    private val _now = MutableStateFlow<NowPlaying?>(null)
    val now: StateFlow<NowPlaying?> = _now.asStateFlow()

    private val _problem = MutableStateFlow<PlaybackException?>(null)
    val problem: StateFlow<PlaybackException?> = _problem.asStateFlow()

    val positionMs: Long get() = controller?.currentPosition ?: 0

    fun connect() {
        if (pending != null) return
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).setListener(object : MediaController.Listener {
            override fun onDisconnected(controller: MediaController) = release()
        }).buildAsync()
        pending = future
        future.addListener({
            if (future.isCancelled || pending !== future) return@addListener
            val ready = runCatching { future.get() }.getOrNull()
            if (ready == null) {
                pending = null
                return@addListener
            }
            controller = ready
            ready.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = show(player)
            })
            show(ready)
            waiting.forEach { it(ready) }
            waiting.clear()
        }, ContextCompat.getMainExecutor(context))
    }

    fun release() {
        pending?.let { MediaController.releaseFuture(it) }
        pending = null
        controller = null
    }

    private fun show(player: Player) {
        _problem.value = player.playerError
        val item = player.currentMediaItem
        _now.value = item?.let {
            val next = player.nextMediaItemIndex
            NowPlaying(
                songId = it.mediaId,
                metadata = player.mediaMetadata,
                isPlaying = player.isPlaying,
                isLoading = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
                durationMs = player.duration.takeIf { ms -> ms > 0 } ?: player.mediaMetadata.durationMs ?: 0,
                shuffle = player.shuffleModeEnabled,
                repeat = player.repeatMode == Player.REPEAT_MODE_ALL,
                next = if (next >= 0 && next < player.mediaItemCount) player.getMediaItemAt(next).mediaMetadata else null,
            )
        }
    }

    private fun act(block: (MediaController) -> Unit) {
        val ready = controller
        if (ready != null) {
            block(ready)
        } else {
            waiting += block
            connect()
        }
    }

    fun play(songs: List<Song>, startAt: Int, shuffle: Boolean = false) = act {
        val downloads = context.graph.downloads
        it.shuffleModeEnabled = shuffle
        it.setMediaItems(songs.map { song -> song.toMediaItem(downloads.key(song.id)) }, startAt, 0)
        it.prepare()
        it.play()
    }

    fun toggle() = act {
        val stopped = it.playbackState == Player.STATE_IDLE || it.playbackState == Player.STATE_ENDED
        if (it.playWhenReady && !stopped) {
            it.pause()
        } else {
            // After an error the player is idle and has to load again, from where it stopped.
            if (it.playbackState == Player.STATE_IDLE) it.prepare()
            if (it.playbackState == Player.STATE_ENDED) it.seekToDefaultPosition(0)
            it.play()
        }
    }

    fun next() = act { it.seekToNext() }
    fun previous() = act { it.seekToPrevious() }
    fun seek(ms: Long) = act { it.seekTo(ms) }
    fun shuffle() = act { it.shuffleModeEnabled = !it.shuffleModeEnabled }
    fun repeat() = act { it.repeatMode = if (it.repeatMode == Player.REPEAT_MODE_ALL) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ALL }

    fun stop() = controller?.run {
        stop()
        clearMediaItems()
    }
}
