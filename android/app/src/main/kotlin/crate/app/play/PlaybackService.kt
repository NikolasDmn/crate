package crate.app.play

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.audiofx.AudioEffect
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
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import crate.app.MainActivity
import crate.app.graph
import crate.core.Catalog
import crate.core.isVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import kotlin.math.pow

/**
 * Owns the player, so music carries on with the screen off or the app closed.
 *
 * The whole queue is handed to one ExoPlayer. It opens the next song early and
 * writes it to the same audio output, which is what makes albums gapless.
 */
class PlaybackService : MediaLibraryService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val saver = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private lateinit var player: ExoPlayer
    private var session: MediaLibrarySession? = null

    /** The account the queue belongs to. Empty while there is none, or while queues are being swapped. */
    private var account = ""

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
        restore(SavedQueue.load(this, graph.accountKey))
        account = graph.accountKey
        player.addListener(Listener())
        probe?.onPlayer(player)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        session = MediaLibrarySession.Builder(this, player, Requests())
            .setSessionActivity(open)
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader.Builder(this).setDataSourceFactory(graph.source).build()))
            .build()
        audioSession = player.audioSessionId
        tellEqualiser(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
        scope.launch { everySecond() }
        scope.launch { graph.session.collectLatest { if (graph.accountKey != account) swap(graph.accountKey) } }
        scope.launch { SleepTimer.sleep.collectLatest { sleep(it) } }
        scope.launch { graph.settings.choices.collectLatest { setVolume() } }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        save()
        PlayerWidget.show(this, player.currentMediaItem?.queueEntry()?.song, false)
        tellEqualiser(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        audioSession = 0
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

    // The phone's own equaliser, or an app for it, works on this sound only when it knows about it.
    private fun tellEqualiser(action: String) = sendBroadcast(
        Intent(action).putExtra(AudioEffect.EXTRA_AUDIO_SESSION, player.audioSessionId).putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName),
    )

    // --- Remembering the queue ---

    private fun restore(saved: SavedQueue?) {
        if (saved == null || saved.entries.isEmpty()) return
        player.repeatMode = saved.repeat
        player.shuffleModeEnabled = saved.shuffle
        player.setMediaItems(
            saved.entries.map { ready(it.song.toMediaItem(it.place, it.from, it.added)) },
            saved.index.coerceIn(saved.entries.indices), saved.positionMs,
        )
    }

    /** Another account is on screen: its queue comes back where it stopped, and this one is put away. */
    private suspend fun swap(to: String) {
        if (graph.account(account) != null) save()
        account = ""
        SleepTimer.off()
        player.stop()
        player.clearMediaItems()
        player.shuffleModeEnabled = false
        val saved = withContext(saver) { SavedQueue.load(this@PlaybackService, to) }
        if (player.mediaItemCount == 0) restore(saved)
        account = to
        CarLibrary.LISTS.forEach { session?.notifyChildrenChanged(it, Int.MAX_VALUE, null) }
    }

    private fun save() {
        val account = account.ifEmpty { return }
        val entries = (0 until player.mediaItemCount).mapNotNull { player.getMediaItemAt(it).queueEntry() }
        val queue = if (entries.isEmpty()) null else SavedQueue(
            entries.map { SavedQueue.Entry(it.song, it.place, it.from, it.added) },
            player.currentMediaItemIndex, player.currentPosition, player.shuffleModeEnabled, player.repeatMode,
        )
        val context = applicationContext
        saver.executor.execute { runCatching { SavedQueue.save(context, account, queue) } }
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
                player.currentMediaItem?.queueEntry()?.takeIf { !it.song.isVideo }?.let { entry ->
                    graph.store.value?.addPlay(entry.song.id)
                    graph.sync.soon()
                }
            }
        }
    }

    private inner class Listener : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) =
            PlayerWidget.show(this@PlaybackService, player.currentMediaItem?.queueEntry()?.song, player.isPlaying)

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
            if (account.isEmpty()) return // A queue that comes back is already in its order.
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

    /**
     * Controllers send songs by id. Their addresses are rebuilt here, never taken from the caller.
     * Android Auto browses [CarLibrary] and sends one of its ids, or the words that were spoken.
     */
    private inner class Requests : MediaLibrarySession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            if (mediaItems.all { it.queueEntry() != null }) return Futures.immediateFuture(mediaItems.map { ready(it) }.toMutableList())
            return later { library -> mediaItems.flatMap { item -> library?.pickFor(item)?.items().orEmpty() }.toMutableList() }
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
            startIndex: Int, startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val asked = mediaItems.singleOrNull()?.takeIf { it.queueEntry() == null }
                ?: return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            return later { library ->
                val pick = library?.pickFor(asked) ?: throw UnsupportedOperationException("Nothing to play")
                pick.recent?.let(graph.settings::played)
                player.shuffleModeEnabled = pick.shuffle
                MediaSession.MediaItemsWithStartPosition(pick.items(), if (pick.shuffle) 0 else pick.start, 0)
            }
        }

        // Play on a headphone, or the phone's own media card, after the app was stopped.
        override fun onPlaybackResumption(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            if (player.mediaItemCount == 0) return Futures.immediateFailedFuture(UnsupportedOperationException("Nothing to resume"))
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(
                    List(player.mediaItemCount) { player.getMediaItemAt(it) }, player.currentMediaItemIndex, player.currentPosition,
                ),
            )
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(CarLibrary(this@PlaybackService, Catalog(), emptyList()).root(), params))

        override fun onGetItem(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = later { library ->
            library?.item(mediaId)?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        }

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = later { library ->
            withContext(Dispatchers.Default) { library?.children(parentId) }?.let { page(it, page, pageSize, params) }
                ?: LibraryResult.ofError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED)
        }

        override fun onSearch(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = later { library ->
            session.notifySearchResultChanged(browser, query, withContext(Dispatchers.Default) { library?.search(query)?.size } ?: 0, params)
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = later { library ->
            page(withContext(Dispatchers.Default) { library?.search(query) }.orEmpty(), page, pageSize, params)
        }

        private fun page(all: List<MediaItem>, page: Int, size: Int, params: LibraryParams?) =
            LibraryResult.ofItemList(ImmutableList.copyOf(all.drop((page.toLong() * size).coerceAtMost(all.size.toLong()).toInt()).take(size)), params)

        private fun CarLibrary.pickFor(item: MediaItem) = item.requestMetadata.searchQuery?.let(::asked) ?: pick(item.mediaId)

        private fun CarLibrary.Pick.items(): List<MediaItem> =
            songs.mapIndexed { i, song -> ready(song.toMediaItem(i.toDouble(), from)) }.let { if (shuffle) it.shuffled() else it }

        /** Answers once the library was read from the phone. Null when nobody is signed in. */
        private fun <T : Any> later(answer: suspend (CarLibrary?) -> T): ListenableFuture<T> {
            val future = SettableFuture.create<T>()
            scope.launch {
                try {
                    val catalog = withTimeoutOrNull(8_000) { graph.store.value?.catalog?.filterNotNull()?.first() }
                    future.set(answer(catalog?.let { CarLibrary(this@PlaybackService, it, graph.settings.choices.value.recent) }))
                } catch (e: Exception) {
                    future.setException(e)
                    if (e is CancellationException) throw e
                }
            }
            return future
        }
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

        /** For the phone's equaliser. 0 while there is no player. */
        @Volatile
        var audioSession = 0
            private set
    }
}
