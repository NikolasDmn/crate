package crate.app.play

import android.content.Context
import android.net.ConnectivityManager
import android.os.PowerManager
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import crate.app.graph
import crate.app.has
import crate.core.ServerError
import crate.core.Stumbles
import crate.core.Stumbles.Step
import crate.core.Stumbles.Why
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps the music going when a song doesn't play. [Stumbles] has the rules. Main thread only. */
class Recovery(
    context: Context,
    private val scope: CoroutineScope,
    /** The sleep timer ends the music with this song. */
    private val stopsHere: () -> Boolean,
    private val player: () -> Player,
) {
    private val graph = context.graph
    private val network = context.getSystemService(ConnectivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val stumbles = Stumbles()
    private var again: Job? = null
    private var byItself = false

    /** Play was pressed after the music had stopped, unless this class did it. */
    fun loading() {
        if (!byItself) stumbles.asked()
    }

    fun loaded() = stumbles.loaded()
    fun moved() = stumbles.moved()
    fun heard() = stumbles.heard()

    fun on(error: PlaybackException) {
        val player = player()
        val why = why(error)
        val more = player.hasNextMediaItem() && player.repeatMode != Player.REPEAT_MODE_ONE
        // The next song is opened while this one still plays, so its trouble can show in the last seconds of this one.
        if (why != Why.OTHER && more && player.duration > ENDING_MS && player.currentPosition > player.duration - ENDING_MS) {
            if (!stopsHere()) return go(player.nextMediaItemIndex)
            player.pause()
            return SleepTimer.off()
        }
        // A speaker plays nothing from the phone.
        val here = if (player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE) null else nextHere(player)
        when (val step = stumbles.next(why, network.activeNetwork == null, player.currentPosition > 1_000, here != null)) {
            is Step.Again -> again(player, step)
            Step.Next -> if (more) {
                graph.tell("Can’t play ${title(player)}")
                go(player.nextMediaItemIndex)
            }
            Step.NextHere -> {
                graph.tell("No connection. Skipped to a song on this phone.")
                go(here!!)
            }
            Step.Stop -> Unit
        }
    }

    private fun title(player: Player) = player.currentMediaItem?.queueEntry()?.song?.title ?: "this song"

    private fun again(player: Player, step: Step.Again) {
        val key = player.currentMediaItem?.localConfiguration?.customCacheKey
        again?.cancel()
        again = scope.launch {
            if (step.fresh && key != null) withContext(Dispatchers.IO) { graph.forgetStream(key) }
            // A player that stopped doesn't keep the phone awake, and a sleeping phone would not try again.
            val awake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "crate:again")
            awake.acquire(step.afterS * 1_000L + 5_000)
            try {
                await(player, step.afterS * 1_000L)
                if (player.playWhenReady && player.playerError != null) prepare(player)
                delay(1_000) // from here on the player keeps it awake
            } finally {
                if (awake.isHeld) awake.release()
            }
        }
    }

    /** Waits this long, or until the phone is out of the tunnel. Pausing ends it. */
    private suspend fun await(player: Player, ms: Long) {
        withTimeoutOrNull(ms) {
            while (player.playWhenReady && network.activeNetwork != null) delay(500)
            while (player.playWhenReady && network.activeNetwork == null) delay(500)
            delay(500) // a new connection needs a moment
        }
    }

    // Not from inside the callback: other listeners would then hear of the move before the error.
    private fun go(index: Int) {
        val player = player()
        val entry = player.currentMediaItem?.queueEntry()?.entry
        again?.cancel()
        again = scope.launch(Dispatchers.Main) {
            // Somebody chose another song meanwhile.
            if (player.playerError == null || player.currentMediaItem?.queueEntry()?.entry != entry || index >= player.mediaItemCount) return@launch
            player.seekToDefaultPosition(index)
            prepare(player)
        }
    }

    private fun prepare(player: Player) {
        byItself = true
        player.prepare()
        byItself = false
    }

    /** The first song after this one that plays without a connection. */
    private fun nextHere(player: Player): Int? = (player.currentMediaItemIndex + 1 until player.mediaItemCount).firstOrNull { at ->
        val item = player.getMediaItemAt(at)
        val song = item.queueEntry()?.song ?: return@firstOrNull false
        graph.downloads.copies.value.has(song) || item.localConfiguration?.customCacheKey?.let(graph::holds) == true
    }

    /** The player tries a few times by itself before it gives up. Not for a song that isn't there. */
    object Retries : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val gone = generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }.take(10).any {
                it is HttpDataSource.InvalidContentTypeException || it is HttpDataSource.InvalidResponseCodeException && it.responseCode in listOf(404, 410)
            }
            return if (gone) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    private companion object {
        const val ENDING_MS = 2_000L

        fun why(error: PlaybackException): Why {
            val causes = generateSequence<Throwable>(error) { it.cause }.take(10)
            causes.firstNotNullOfOrNull { it as? ServerError }?.let {
                return when (it) {
                    is ServerError.Unreachable -> Why.LOST
                    is ServerError.Failed, is ServerError.Gone -> Why.GONE
                    else -> Why.OTHER
                }
            }
            causes.firstNotNullOfOrNull { it as? HttpDataSource.InvalidResponseCodeException }?.let {
                return when (it.responseCode) {
                    404, 410 -> Why.GONE
                    408, 429, in 500..599 -> Why.LOST
                    else -> Why.OTHER
                }
            }
            return when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> Why.LOST
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE -> Why.GONE
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FAILED, PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> Why.BROKEN
                else -> Why.OTHER
            }
        }
    }
}
