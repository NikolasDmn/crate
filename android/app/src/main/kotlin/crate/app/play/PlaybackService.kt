package crate.app.play

import androidx.media3.common.PlaybackException
import crate.core.Listen
import crate.core.Shuffle
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.audiofx.AudioEffect
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.RemoteCastPlayer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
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
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionCommand
import androidx.media3.session.CommandButton
import android.os.Bundle
import android.os.PowerManager
import androidx.media3.session.SessionError
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import crate.app.MainActivity
import crate.app.graph
import crate.app.has
import crate.core.Heard
import crate.core.Tone
import crate.core.isVideo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Owns the player, so music carries on with the screen off or the app closed.
 *
 * The whole queue is handed to one ExoPlayer. It opens the next song early and
 * writes it to the same audio output, which is what makes albums gapless.
 */
class PlaybackService : MediaLibraryService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Plays on this phone. */
    private lateinit var phone: ExoPlayer

    /** Plays here or on a speaker: [phone] itself until casting is switched on, then a player that can move. */
    private lateinit var player: Player
    private val listener = Listener()
    private val casting get() = player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE
    private var session: MediaLibrarySession? = null

    private lateinit var queue: PlayQueue
    private val recovery by lazy { Recovery(this, scope, ::stopsHere) { player } }

    private val shaper = Shaper()
    /** The same for the player that plays out a song's end while crossfading. */
    private val tailShaper = Shaper()
    private lateinit var crossfader: Crossfader
    private lateinit var loudness: Loudness
    private var askedFor: String? = null
    private var heardMs = 0L
    private var counted = false

    override fun onCreate() {
        super.onCreate()
        phone = ExoPlayer.Builder(this, Renderers(this, shaper))
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(graph.playbackSource, DefaultExtractorsFactory().setConstantBitrateSeekingAlwaysEnabled(true))
                    .setLoadErrorHandlingPolicy(Recovery.Retries),
            )
            .setLoadControl(LookAhead.patientLoading(this))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        // Shuffling really reorders the queue, so the queue page always shows what comes next.
        player = phone
        phone.setShuffleOrder(ShuffleOrder.UnshuffledShuffleOrder(0))
        queue = PlayQueue(this, phone, QueueHost())
        queue.open()
        player.addListener(listener)
        probe?.onPlayer(phone)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        session = MediaLibrarySession.Builder(this, player, Requests())
            .setSessionActivity(open)
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader.Builder(this).setDataSourceFactory(graph.source).build()))
            .build()
        audioSession = phone.audioSessionId
        // What is connected now was there before; only what arrives from here on counts.
        scope.launch { graph.outputs.now.drop(1).collectLatest { arrived(it) } }
        setListener(object : MediaSessionService.Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                // Without it Android would stop the music after a moment.
                player.pause()
                Habits.offer(this@PlaybackService, graph.outputs.now.value)
            }
        })
        scope.launch { graph.guests.serve(this@PlaybackService, queue) }
        scope.launch { PageSongs(this@PlaybackService, graph, queue) { player.isPlaying }.serve() }
        // The heart follows changes made in the app or brought in by a sync.
        scope.launch { graph.store.collectLatest { store -> store?.catalog?.collect { buttons() } } }
        loudness = Loudness(this, scope, phone, { player }, { crossfader.level })
        crossfader = Crossfader(
            phone, ::tailPlayer, { graph.settings.choices.value.crossfade }, { graph.waveforms.of(it) },
            { !casting && !stopsHere() }, loudness::set,
        )
        scope.launch { crossfader.run() }
        scope.launch { loudness.measure() }
        tellEqualiser(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
        scope.launch { everySecond() }
        scope.launch { LookAhead(this@PlaybackService, graph).run { if (casting) null else player } }
        scope.launch {
            graph.session.collectLatest {
                if (graph.accountKey == queue.account) return@collectLatest
                queue.swap(graph.accountKey)
                CarLibrary.LISTS.forEach { session?.notifyChildrenChanged(it, Int.MAX_VALUE, null) }
            }
        }
        scope.launch { SleepTimer.sleep.collectLatest { sleep(it) } }
        scope.launch { graph.settings.choices.collectLatest { loudness.set() } }
        scope.launch {
            combine(graph.settings.choices, graph.outputs.now) { choices, output -> choices.tones[output.key]?.heard ?: Tone.FLAT }
                .distinctUntilChanged().collect {
                    shaper.set(it)
                    tailShaper.set(it)
                }
        }
        scope.launch {
            graph.settings.choices.map { it.mono }.distinctUntilChanged().collect {
                shaper.mono = it
                tailShaper.mono = it
            }
        }
        scope.launch { graph.settings.choices.map { it.speed }.distinctUntilChanged().collect(phone::setPlaybackSpeed) }
        scope.launch { graph.settings.choices.map { it.skipSilence }.distinctUntilChanged().collect { phone.skipSilenceEnabled = it } }
        scope.launch { graph.settings.choices.map { it.notificationModes }.distinctUntilChanged().collect { buttons() } }
        scope.launch { graph.settings.choices.map { it.cast }.distinctUntilChanged().collect { if (it) startCasting() else stopCasting() } }
    }

    // Plays nothing but the last seconds of a song. Audio focus and the headphones are [phone]'s business.
    private fun tailPlayer() = ExoPlayer.Builder(this, Renderers(this, tailShaper))
        .setMediaSourceFactory(DefaultMediaSourceFactory(graph.playbackSource, DefaultExtractorsFactory().setConstantBitrateSeekingAlwaysEnabled(true)))
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
            false,
        )
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()
        // The phone's own equaliser works on both.
        .also { it.audioSessionId = phone.audioSessionId }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        queue.save()
        PlayerWidget.show(this, player.currentMediaItem?.queueEntry()?.song, false)
        tellEqualiser(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        audioSession = 0
        scope.cancel()
        queue.close()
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
        Intent(action).putExtra(AudioEffect.EXTRA_AUDIO_SESSION, phone.audioSessionId).putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName),
    )

    // --- Chromecast ---

    private fun startCasting() {
        if (player !== phone || !Casting.isPossible(this)) return
        Casting.start(this)
        val both = CastPlayer.Builder(this).setLocalPlayer(phone)
            .setRemotePlayer(RemoteCastPlayer.Builder(this).setMediaItemConverter(CastItems(graph)).build())
            .setTransferCallback(queue::move).build()
        phone.removeListener(listener)
        both.addListener(listener)
        player = both
        session?.player = both
    }

    private fun stopCasting() {
        if (player !== phone) Casting.stop(this)
    }

    private fun tellShuffle() {
        buttons()
        session?.setSessionExtras(Bundle().apply { putBoolean(SHUFFLED, queue.shuffled) })
    }

    private inner class QueueHost : PlayQueue.Host {
        override val player: Player get() = this@PlaybackService.player
        override val casting: Boolean get() = this@PlaybackService.casting
        override val stopsHere: Boolean get() = this@PlaybackService.stopsHere()
        override fun stopCasting() = this@PlaybackService.stopCasting()
        override fun announce(songs: Int) = this@PlaybackService.announce(songs)
        override fun onShuffled() = tellShuffle()
    }

    // --- What the rest of the phone sees of the queue ---

    /**
     * Android passes the list to every listener again at each change, Bluetooth among them, which runs out
     * of memory over a very long one. Then they get the playing song only. The app itself always sees it all.
     * Has to be told before a long list is set, and after a shorter one took its place.
     */
    private fun announce(songs: Int) {
        val session = session ?: return
        val outside = session.mediaNotificationControllerInfo ?: return
        val whole = songs <= LONGEST_SHARED
        if (whole == sharesQueue) return
        sharesQueue = whole
        val commands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
        session.setAvailableCommands(
            outside, SESSION_COMMANDS,
            if (whole) commands else commands.buildUpon().remove(Player.COMMAND_GET_TIMELINE).build(),
        )
    }

    private var sharesQueue = true

    // --- The buttons beside the controls ---

    /** What they show now: the song and its heart, then shuffle and repeat if those are asked for. */
    private var shown: Pair<Pair<String, Boolean>?, Pair<Boolean, Int>?>? = null

    private fun favouriteNow(): Pair<String, Boolean>? {
        val song = player.currentMediaItem?.queueEntry()?.song?.takeIf { !it.isVideo } ?: return null
        return song.id to (graph.store.value?.catalog?.value?.song(song.id)?.favourite ?: song.favourite)
    }

    private suspend fun arrived(output: Output) {
        if (!Habits.greet(this, output) || casting || player.isPlaying || player.mediaItemCount == 0) return
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition(0)
        player.play()
    }

    private val cars = mutableSetOf<MediaSession.ControllerInfo>()

    /** Puts a heart, and shuffle and repeat if wanted, on the notification and the lock screen. */
    private fun buttons() {
        val session = session ?: return
        val modes = if (graph.settings.choices.value.notificationModes || cars.isNotEmpty()) (if (casting) queue.shuffled else player.shuffleModeEnabled) to player.repeatMode else null
        val now = favouriteNow() to modes
        if (now == shown) return
        shown = now
        val heart = now.first?.let { (_, on) ->
            CommandButton.Builder(if (on) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
                .setSessionCommand(FAVOURITE)
                .setDisplayName(if (on) "Remove from favourites" else "Add to favourites")
                .build()
        }
        val shuffle = modes?.let { (on, _) ->
            CommandButton.Builder(if (on) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
                .setSessionCommand(SWITCH_SHUFFLE)
                .setDisplayName(if (on) "Shuffle off" else "Shuffle on")
                .build()
        }
        val repeat = modes?.let { (_, mode) ->
            val (icon, next) = when (mode) {
                Player.REPEAT_MODE_ALL -> CommandButton.ICON_REPEAT_ALL to "Repeat this song"
                Player.REPEAT_MODE_ONE -> CommandButton.ICON_REPEAT_ONE to "Repeat off"
                else -> CommandButton.ICON_REPEAT_OFF to "Repeat everything"
            }
            CommandButton.Builder(icon).setSessionCommand(SWITCH_REPEAT).setDisplayName(next).build()
        }
        session.setMediaButtonPreferences(listOfNotNull(heart, shuffle, repeat))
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
            // Asked once for each song that turns out to be the last.
            val entry = player.currentMediaItem?.queueEntry()?.entry
            if (entry != askedFor && queue.atTheEnd()) {
                askedFor = entry
                scope.launch { queue.goOn() }
            }
            heardMs += (passed * player.playbackParameters.speed).toLong()
            if (heardMs > 5_000) recovery.heard()
            if (++ticks % 15 == 0) queue.save()
            // Not known for a song the server converts on the way.
            val length = player.duration.takeIf { it > 0 } ?: player.currentMediaItem?.queueEntry()?.song?.durationMs ?: 0
            // Half the song, or four minutes of a long one.
            if (!counted && length > 0 && heardMs >= minOf(length / 2, 240_000)) {
                counted = true
                val song = player.currentMediaItem?.queueEntry()?.song ?: continue
                graph.diaries.heard(Heard(song.title, song.artist, if (song.isVideo) "" else song.album, length, System.currentTimeMillis() - heardMs))
                if (!song.isVideo) {
                    graph.store.value?.addPlay(song.id)
                    val heard = Listen(song.id, System.currentTimeMillis())
                    val whose = queue.account
                    if (whose.isNotEmpty()) graph.scope.launch(Dispatchers.IO) { graph.history.add(whose, heard) }
                    graph.sync.soon()
                }
            }
        }
    }

    private inner class Listener : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            PlayerWidget.show(this@PlaybackService, player.currentMediaItem?.queueEntry()?.song, player.isPlaying)
            buttons()
        }

        // Before anything else hears of the change: this is the last that is known of the song left behind.
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (oldPosition.mediaItem?.queueEntry()?.entry != newPosition.mediaItem?.queueEntry()?.entry) {
                queue.note(oldPosition.mediaItem, oldPosition.positionMs)
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION || crossfader.moving) queue.heard(oldPosition.mediaItem)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_BUFFERING) recovery.loading()
            if (playbackState == Player.STATE_READY) recovery.loaded()
            if (playbackState == Player.STATE_ENDED) queue.heard(player.currentMediaItem)
        }

        override fun onPlayerError(error: PlaybackException) = recovery.on(error)

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            recovery.moved()
            heardMs = 0
            counted = false
            queue.resume(reason)
            holdAtEnd()
            loudness.songChanged()
            if (casting) onSpeaker(reason)
            queue.save()
            // Afterwards, for the same reason as shuffling.
            scope.launch(Dispatchers.Main) { queue.freshRound() }
        }

        private fun onSpeaker(reason: Int) {
            val album = { index: Int -> player.getMediaItemAt(index).queueEntry()?.song?.albumId }
            val over = when (SleepTimer.sleep.value) {
                Sleep.EndOfSong -> true
                Sleep.EndOfAlbum -> player.currentMediaItemIndex.let { it > 0 && album(it - 1) != album(it) }
                else -> false
            }
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && over) {
                player.pause()
                SleepTimer.off()
            }
            fetchNext()
            val more = queue.window.more(player.mediaItemCount - 1 - player.currentMediaItemIndex)
            if (more.isNotEmpty()) player.addMediaItems(more)
        }

        /** The speaker asks for a YouTube song only once, so the server starts on it early. */
        private fun fetchNext() {
            val crate = graph.crate.server.value ?: return
            val next = player.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET } ?: return
            val song = player.getMediaItemAt(next).queueEntry()?.song?.takeIf { it.isVideo } ?: return
            scope.launch { runCatching { crate.audioOf(song.id) } }
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                if (timeline.windowCount > LONGEST_SHARED) announce(timeline.windowCount) else scope.launch {
                    // Shuffling empties a long queue for a moment, and fills it again.
                    delay(1_000)
                    announce(player.mediaItemCount)
                }
                holdAtEnd()
                loudness.set()
                queue.save()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) queue.save()
        }

        // It can be changed while paused, and nothing else would save it before the app is stopped.
        override fun onRepeatModeChanged(repeatMode: Int) {
            holdAtEnd()
            queue.save()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // Only in the middle of a song: a song's own beginning is left as it was made.
            if (playWhenReady && !casting && phone.currentPosition > 1_000) loudness.comeUp()
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) SleepTimer.off()
        }

        // Not from inside this callback: other listeners would then hear of each step only
        // after the last one, and the session stops the app over a queue that doesn't match.
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            // A queue that comes back is already in its order, and a speaker has no switch to speak of.
            if (queue.account.isEmpty() || casting || shuffleModeEnabled == queue.shuffled) return
            queue.shuffled = shuffleModeEnabled
            scope.launch(Dispatchers.Main) { if (queue.shuffled == shuffleModeEnabled) queue.reorder(shuffleModeEnabled) }
        }
    }

    // --- Sleep timer ---

    private suspend fun sleep(sleep: Sleep?) {
        loudness.back()
        holdAtEnd()
        if (sleep !is Sleep.At) return
        val left = (sleep.time - System.currentTimeMillis() - Loudness.FADE_MS).coerceAtLeast(0)
        // While a speaker plays nothing else keeps the phone awake, and the time stands still on a sleeping phone.
        val awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "crate:sleep")
        awake.acquire(left + Loudness.FADE_MS + 5_000)
        try {
            delay(left)
            loudness.fadeOut()
            player.pause()
        } finally {
            if (awake.isHeld) awake.release()
        }
        SleepTimer.off() // starts this function again, which restores the volume
    }

    /** The sleep timer is waiting for this song to finish. */
    private fun stopsHere() = when (SleepTimer.sleep.value) {
        Sleep.EndOfSong -> true
        Sleep.EndOfAlbum -> player.nextMediaItemIndex.let { next ->
            next == C.INDEX_UNSET ||
                player.getMediaItemAt(next).queueEntry()?.song?.albumId != player.currentMediaItem?.queueEntry()?.song?.albumId
        }
        else -> false
    }

    private fun holdAtEnd() {
        phone.pauseAtEndOfMediaItems = stopsHere()
    }

    /**
     * Controllers send songs by id. Their addresses are rebuilt here, never taken from the caller.
     * Android Auto sends an id of its [CarDesk], or the words that were spoken.
     */
    private inner class Requests : CarDesk(this@PlaybackService, this@PlaybackService.scope, this@PlaybackService.queue) {
        override fun onConnectAsync(session: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.ConnectionResult> =
            Futures.immediateFuture(allow(session, controller))

        override fun onCustomCommand(
            session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand == SHUFFLE) {
                val on = args.getBoolean(SHUFFLED, !queue.shuffled)
                val mix = args.getBoolean(REORDER, true) && on != queue.shuffled
                queue.shuffled = on
                if (casting && mix) queue.reorder(on)
                tellShuffle()
                queue.save()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand == SWITCH_SHUFFLE) {
                if (casting) return onCustomCommand(session, controller, SHUFFLE, Bundle.EMPTY)
                player.shuffleModeEnabled = !player.shuffleModeEnabled
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand == SWITCH_REPEAT) {
                player.repeatMode = when (player.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand != FAVOURITE) return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            favouriteNow()?.let { (id, on) ->
                graph.store.value?.setFavourite(id, !on)
                graph.sync.soon()
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            // The car's playing screen has shuffle and repeat, whatever the notification is set to show.
            if (session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)) {
                cars += controller
                buttons()
            }
            if (!session.isMediaNotificationController(controller)) return
            sharesQueue = true // what a new connection starts with
            announce(player.mediaItemCount)
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (cars.remove(controller)) buttons()
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            if (mediaItems.all { it.queueEntry() != null }) return Futures.immediateFuture(queue.adding(mediaItems.map { queue.ready(it) }).toMutableList())
            return later { library -> queue.adding(mediaItems.flatMap { item -> library?.pickFor(item)?.items().orEmpty() }).toMutableList() }
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
            startIndex: Int, startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val asked = mediaItems.singleOrNull()?.takeIf { it.queueEntry() == null }
                ?: return try {
                    Futures.immediateFuture(queue.queueOf(mediaItems.filter { it.queueEntry() != null }.map { queue.ready(it) }, startIndex, startPositionMs))
                } catch (e: UnsupportedOperationException) {
                    Futures.immediateFailedFuture(e)
                }
            return later { library ->
                val pick = library?.pickFor(asked) ?: throw UnsupportedOperationException("Nothing to play")
                pick.recent?.let(graph.settings::played)
                // Set first: the songs come in their order, and the switch would mix them again.
                queue.shuffled = pick.shuffle
                if (casting) tellShuffle() else player.shuffleModeEnabled = pick.shuffle
                queue.queueOf(pick.items(), if (pick.shuffle) 0 else pick.start, 0)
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
    }

    private class Renderers(context: Context, private val shaper: Shaper) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, floatOutput: Boolean, playbackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(shaper, *probe?.processors.orEmpty())).build()
    }

    /** Lets a test listen in on the player and on the exact samples sent to the audio output. */
    interface Probe {
        val processors: Array<AudioProcessor>
        fun onPlayer(player: ExoPlayer)
    }

    companion object {
        internal const val LONGEST_SHARED = 300

        /** How often a paused song was brought back up softly. */
        @VisibleForTesting
        @Volatile
        var softStarts = 0

        /** From this length on, a song goes on where it was left. */
        @VisibleForTesting
        @Volatile
        var longSong = 15 * 60_000L

        @VisibleForTesting
        @Volatile
        var probe: Probe? = null

        /**
         * Android hides most apps from this one, and the player library trusts only what it can see. A launcher or a
         * watch app that shows the player would get no answer to its buttons. So the buttons work for everyone.
         * Changing the queue stays with this app, the system, and whatever else is known.
         */
        @VisibleForTesting
        fun allow(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val answer = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
            // Changing favourites stays with this app, the system, and whatever else is known.
            if (controller.isTrusted) answer.setAvailableSessionCommands(SESSION_COMMANDS)
            if (!controller.isTrusted) answer.setAvailablePlayerCommands(
                MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_PLAYER_COMMANDS.buildUpon().addAll(
                    Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP,
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
                    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE,
                ).build(),
            )
            return answer.build()
        }

        private val FAVOURITE = SessionCommand("crate.favourite", Bundle.EMPTY)
        /** The shuffle switch while casting. Arguments: [SHUFFLED], and [REORDER] false for a queue already in its order. */
        val SHUFFLE = SessionCommand("crate.shuffle", Bundle.EMPTY)
        const val SHUFFLED = "shuffled"
        const val REORDER = "reorder"
        private val SWITCH_SHUFFLE = SessionCommand("crate.switch-shuffle", Bundle.EMPTY)
        private val SWITCH_REPEAT = SessionCommand("crate.switch-repeat", Bundle.EMPTY)
        private val SESSION_COMMANDS
            get() = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon().add(FAVOURITE).add(SHUFFLE).add(SWITCH_SHUFFLE).add(SWITCH_REPEAT).build()

        /** For the phone's equaliser. 0 while there is no player. */
        @Volatile
        var audioSession = 0
            private set
    }
}
