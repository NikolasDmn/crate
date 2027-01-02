package crate.app.play

import crate.app.graph
import crate.core.Shuffle
import android.content.ComponentName
import android.os.Bundle
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import crate.core.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NowPlaying(
    val entry: QueueEntry,
    val isPlaying: Boolean,
    val isLoading: Boolean,
    val durationMs: Long,
    val shuffle: Boolean,
    val repeat: Int,
    /** Playing on a speaker instead of this phone. */
    val casting: Boolean = false,
) {
    val song get() = entry.song
}

/** The queue and which entry is playing. */
data class Queue(val entries: List<QueueEntry> = emptyList(), val index: Int = 0) {
    val upcoming get() = entries.drop(index + 1)
}

/** A queue that something else was played over, to go back to. */
data class Earlier(
    val account: String,
    val entries: List<QueueEntry>,
    val index: Int,
    val positionMs: Long,
    val shuffle: Boolean,
) {
    val song get() = entries[index].song

    /** The album or playlist it was. What was added by hand says nothing about that. */
    val name get() = nameOf(entries)

    companion object {
        fun nameOf(entries: List<QueueEntry>) = entries.firstOrNull { !it.added }?.from.orEmpty()
    }
}

/** The interface's end of the connection to [PlaybackService]. */
class PlayerLink(private val context: Context) {
    private var pending: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val waiting = mutableListOf<(MediaController) -> Unit>()

    private val _now = MutableStateFlow<NowPlaying?>(null)
    val now: StateFlow<NowPlaying?> = _now.asStateFlow()

    private val _queue = MutableStateFlow(Queue())
    val queue: StateFlow<Queue> = _queue.asStateFlow()

    private val _earlier = MutableStateFlow<Earlier?>(null)
    val earlier: StateFlow<Earlier?> = _earlier.asStateFlow()

    private val _problem = MutableStateFlow<PlaybackException?>(null)
    val problem: StateFlow<PlaybackException?> = _problem.asStateFlow()

    val positionMs: Long get() = controller?.currentPosition ?: 0

    fun connect() {
        if (pending != null) return
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).setListener(object : MediaController.Listener {
            override fun onDisconnected(controller: MediaController) = release()
            override fun onExtrasChanged(controller: MediaController, extras: Bundle) = show(controller)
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
                override fun onEvents(player: Player, events: Player.Events) {
                    if (events.contains(Player.EVENT_TIMELINE_CHANGED)) showQueue(player)
                    show(player)
                }
            })
            showQueue(ready)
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

    private fun showQueue(player: Player) {
        val entries = (0 until player.mediaItemCount).mapNotNull { player.getMediaItemAt(it).queueEntry() }
        _queue.value = Queue(entries, player.currentMediaItemIndex)
    }

    private fun show(player: Player) {
        _problem.value = player.playerError
        if (_queue.value.index != player.currentMediaItemIndex) _queue.value = _queue.value.copy(index = player.currentMediaItemIndex)
        _now.value = player.currentMediaItem?.queueEntry()?.let { entry ->
            NowPlaying(
                entry = entry,
                isPlaying = player.isPlaying,
                isLoading = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
                durationMs = player.duration.takeIf { it > 0 } ?: entry.song.durationMs,
                shuffle = if (casting(player)) controller?.sessionExtras?.getBoolean(PlaybackService.SHUFFLED) == true else player.shuffleModeEnabled,
                repeat = player.repeatMode,
                casting = casting(player),
            )
        }
    }

    private fun casting(player: Player) = player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE

    /** A speaker has no shuffle switch of its own; the service keeps one. */
    private fun setShuffle(player: MediaController, on: Boolean) {
        if (casting(player)) {
            val args = Bundle().apply {
                putBoolean(PlaybackService.SHUFFLED, on)
                putBoolean(PlaybackService.REORDER, false)
            }
            player.sendCustomCommand(PlaybackService.SHUFFLE, args)
        } else {
            player.shuffleModeEnabled = on
        }
    }

    private companion object {
        /** Shuffle leaves songs heard within this time for last. */
        const val LATELY_MS = 24 * 60 * 60_000L

        /** Weeks of music. Each entry is decoded once and kept, up to 10,000 of them; a longer queue would be decoded at every change. */
        const val LONGEST = 5_000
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

    /** Keeps the queue before another takes its place. One song, or more of the same album or playlist, is no loss. */
    private fun remember(player: MediaController, from: String) {
        val kept = leaving(player) ?: return
        if (kept.entries.size > 1 && kept.name != from) _earlier.value = kept
    }

    private fun leaving(player: MediaController): Earlier? {
        // A speaker holds only a part of the queue.
        if (casting(player) || player.playbackState == Player.STATE_ENDED) return null
        val queue = _queue.value
        if (queue.index !in queue.entries.indices) return null
        // What was added by hand and not heard yet moves to the new queue, and comes back with it.
        val entries = queue.entries.filterIndexed { i, entry -> i <= queue.index || !entry.added }
        return Earlier(context.graph.accountKey, entries, queue.index, player.currentPosition, player.shuffleModeEnabled)
    }

    /** Back to the queue that was replaced, at the same second. The one playing now can be gone back to in turn. */
    fun goBack() = act {
        val to = _earlier.value?.takeIf { kept -> kept.account == context.graph.accountKey } ?: return@act
        if (casting(it)) return@act
        _earlier.value = leaving(it)
        // Told first that the songs are in their order already, so that the switch doesn't mix them again.
        val inOrder = Bundle().apply {
            putBoolean(PlaybackService.SHUFFLED, to.shuffle)
            putBoolean(PlaybackService.REORDER, false)
        }
        it.sendCustomCommand(PlaybackService.SHUFFLE, inOrder)
        it.shuffleModeEnabled = to.shuffle
        it.setMediaItems(to.entries.map { e -> e.song.toMediaItem(e.place, e.from, e.added) }, to.index, to.positionMs)
        it.prepare()
        it.play()
    }

    fun play(songs: List<Song>, startAt: Int, from: String) = act {
        if (songs.isEmpty()) return@act
        remember(it, from)
        // Choosing a song in a list plays that list in its order.
        setShuffle(it, false)
        val first = (startAt - LONGEST / 10).coerceIn(0, (songs.size - LONGEST).coerceAtLeast(0))
        val part = songs.subList(first, minOf(songs.size, first + LONGEST))
        it.setMediaItems(part.mapIndexed { i, song -> song.toMediaItem((first + i).toDouble(), from) }, startAt - first, 0)
        it.prepare()
        it.play()
    }

    /** Plays what best fits these words, or a shuffle of everything when there are none. */
    fun ask(words: String) = act {
        remember(it, "")
        it.setMediaItem(MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery(words).build()).build())
        it.prepare()
        it.play()
    }

    fun shuffled(all: List<Song>, from: String) = act {
        val songs = Shuffle.without(all, context.graph.settings.choices.value.skipped)
        if (songs.isEmpty()) return@act
        remember(it, from)
        setShuffle(it, true)
        // Each keeps the place it had, for when shuffle is turned off.
        val mixed = Shuffle.fresh(songs.indices.toList(), { i -> songs[i] }, since = System.currentTimeMillis() - LATELY_MS).take(LONGEST)
        it.setMediaItems(mixed.map { i -> songs[i].toMediaItem(i.toDouble(), from) }, 0, 0)
        it.prepare()
        it.play()
    }

    /** [songs] after the playing one, in place of what was still to come. It is not interrupted. */
    fun follow(songs: List<Song>, from: String) = act {
        val now = _queue.value.entries.getOrNull(it.currentMediaItemIndex) ?: return@act
        // Shuffle is left as it is: turning it off would put the whole queue back in order, bringing songs
        // that already played in among these.
        it.removeMediaItems(it.currentMediaItemIndex + 1, it.mediaItemCount)
        it.addMediaItems(songs.mapIndexed { i, song -> song.toMediaItem(now.place + i + 1, from) })
    }

    /** Straight after the playing song. */
    fun playNext(songs: List<Song>) = insert(songs) { 1 }

    /** After what was already added by hand, before the rest of the album or playlist. */
    fun addToQueue(songs: List<Song>) = insert(songs) { queue -> 1 + queue.upcoming.takeWhile { it.added }.size }

    private fun insert(songs: List<Song>, offset: (Queue) -> Int) = act {
        val now = _queue.value.entries.getOrNull(it.currentMediaItemIndex)
        if (now == null) {
            play(songs, 0, songs.firstOrNull()?.album.orEmpty())
            return@act
        }
        val skip = offset(_queue.value)
        val items = songs.mapIndexed { i, song ->
            // Stays next to the playing song when shuffle is turned off.
            song.toMediaItem(now.place + (skip + i) / 10_000.0, now.from, added = true)
        }
        it.addMediaItems(it.currentMediaItemIndex + skip, items)
    }

    /** Carries on with the queue where it stopped. Nothing happens without one. */
    fun resume() = act {
        if (it.mediaItemCount == 0) return@act
        if (it.playbackState == Player.STATE_IDLE) it.prepare()
        if (it.playbackState == Player.STATE_ENDED) it.seekToDefaultPosition(0)
        it.play()
    }

    fun toggle() = act {
        val stopped = it.playbackState == Player.STATE_IDLE || it.playbackState == Player.STATE_ENDED
        if (it.playWhenReady && !stopped) {
            it.pause()
        } else {
            // After an error or a restart the player has to load first, from where it stopped.
            if (it.playbackState == Player.STATE_IDLE) it.prepare()
            if (it.playbackState == Player.STATE_ENDED) it.seekToDefaultPosition(0)
            it.play()
        }
    }

    fun jumpTo(entry: QueueEntry) = act {
        val at = _queue.value.entries.indexOfFirst { other -> other.entry == entry.entry }
        if (at < 0) return@act
        it.seekToDefaultPosition(at)
        if (it.playbackState == Player.STATE_IDLE) it.prepare()
        it.play()
    }

    fun remove(entry: QueueEntry) = act {
        val at = _queue.value.entries.indexOfFirst { other -> other.entry == entry.entry }
        if (at >= 0) it.removeMediaItem(at)
    }

    /** Puts a removed entry back where it was among what is still to come. */
    fun putBack(entry: QueueEntry, upcomingIndex: Int) = act {
        if (it.mediaItemCount == 0 || _queue.value.entries.any { other -> other.entry == entry.entry }) return@act
        val at = (it.currentMediaItemIndex + 1 + upcomingIndex).coerceAtMost(it.mediaItemCount)
        it.addMediaItem(at, entry.song.toMediaItem(entry.place, entry.from, entry.added, entry.entry))
    }

    /** Drops everything after the playing song. */
    fun clearUpcoming() = act { it.removeMediaItems(it.currentMediaItemIndex + 1, it.mediaItemCount) }

    /** Puts cleared entries back, after the playing song. */
    fun putBack(entries: List<QueueEntry>) = act {
        if (it.mediaItemCount == 0) return@act
        val there = _queue.value.entries.mapTo(mutableSetOf()) { other -> other.entry }
        val missing = entries.filter { entry -> entry.entry !in there }
        it.addMediaItems(it.currentMediaItemIndex + 1, missing.map { e -> e.song.toMediaItem(e.place, e.from, e.added, e.entry) })
    }

    /** Puts what is still to come in this order. */
    fun reorder(upcoming: List<QueueEntry>) = act {
        val start = it.currentMediaItemIndex + 1
        val items = (start until it.mediaItemCount).mapNotNull { at -> _queue.value.entries.getOrNull(at)?.let { e -> e.entry to it.getMediaItemAt(at) } }.toMap()
        // Only when both agree on what is there, so nothing is lost if the queue has moved on.
        val ordered = upcoming.mapNotNull { e -> items[e.entry] }
        if (ordered.size == it.mediaItemCount - start && ordered.isNotEmpty()) it.replaceMediaItems(start, it.mediaItemCount, ordered)
    }

    fun move(entry: QueueEntry, upcomingIndex: Int) = act {
        val at = _queue.value.entries.indexOfFirst { other -> other.entry == entry.entry }
        val to = it.currentMediaItemIndex + 1 + upcomingIndex
        if (at >= 0 && to in 0 until it.mediaItemCount && at != to) it.moveMediaItem(at, to)
    }

    fun next() = act { it.seekToNext() }
    fun previous() = act { it.seekToPrevious() }
    fun seek(ms: Long) = act { it.seekTo(ms) }

    /** Jumps back or forward within the playing song, no further than either end of it. */
    fun skip(ms: Long) = act {
        val end = it.duration.takeIf { length -> length > 0 } ?: Long.MAX_VALUE
        it.seekTo((it.currentPosition + ms).coerceIn(0, end))
    }
    fun shuffle() = act {
        if (casting(it)) it.sendCustomCommand(PlaybackService.SHUFFLE, Bundle.EMPTY) else it.shuffleModeEnabled = !it.shuffleModeEnabled
    }

    fun repeat() = act {
        it.repeatMode = when (it.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    fun stop() = controller?.run {
        stop()
        clearMediaItems()
    }
}
