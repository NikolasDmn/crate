package crate.app.play

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.DefaultLoadControl
import crate.app.Graph
import crate.app.has
import crate.core.isVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Fetches the next songs whole while there is a connection, so music goes on through a tunnel.
 * The player itself holds the rest of the playing song (see [patientLoading]).
 */
class LookAhead(
    private val context: Context,
    private val graph: Graph,
    private val source: () -> CacheDataSource = graph.streamSource::createDataSource,
) {
    private val network = context.getSystemService(ConnectivityManager::class.java)

    /** Runs until cancelled. [player] is asked again each time, as casting swaps it. Null while there is nothing to do here. */
    suspend fun run(player: () -> Player?) {
        while (true) {
            val next = player()?.let(::next)
            if (next == null) {
                delay(PAUSE_MS)
                continue
            }
            if (!fetch(next, player)) {
                failed[next.key] = SystemClock.elapsedRealtime()
                delay(PAUSE_MS)
            }
        }
    }

    /** False when the song can't be had. Somebody may pick another song meanwhile: that one gets the whole connection. */
    private suspend fun fetch(next: Wanted, player: () -> Player?): Boolean = coroutineScope {
        val writer = CacheWriter(source(), DataSpec.Builder().setUri(next.uri).setKey(next.key).build(), null, null)
        val work = async(Dispatchers.IO) {
            try {
                runInterruptible { writer.cache() }
                true
            } catch (e: IOException) {
                false
            } finally {
                writer.cancel()
            }
        }
        while (work.isActive) {
            val playing = player()
            if (playing != null && playing.playWhenReady && playing.playbackState == Player.STATE_BUFFERING) {
                // What arrived of it stays, and the rest follows later.
                work.cancelAndJoin()
                return@coroutineScope true
            }
            withTimeoutOrNull(CHECK_MS) { work.join() }
        }
        work.await()
    }

    private class Wanted(val uri: android.net.Uri, val key: String)

    private fun next(player: Player): Wanted? {
        if (!player.playWhenReady || player.playbackState != Player.STATE_READY) return null
        if (network.activeNetwork == null) return null
        // The playing song goes first.
        val left = (player.duration.takeIf { it != C.TIME_UNSET } ?: player.currentMediaItem?.queueEntry()?.song?.durationMs ?: return null) -
            player.currentPosition
        val held = player.totalBufferedDuration
        if (held < minOf(left, ENOUGH_MS) - 1_000) return null
        // Songs the player has reached by itself are written down as it reads them.
        var end = left
        var at = player.currentMediaItemIndex
        while (held >= end - 1_000 && at + 1 < player.mediaItemCount) {
            at++
            end += player.getMediaItemAt(at).queueEntry()?.song?.durationMs ?: 0
        }
        val first = maxOf(at, player.currentMediaItemIndex) + 1
        val metered = network.isActiveNetworkMetered
        val last = minOf(player.currentMediaItemIndex + if (metered) SONGS_ON_MOBILE else SONGS, player.mediaItemCount - 1)
        var bytes = 0L
        for (index in first..last) {
            val item = player.getMediaItemAt(index)
            val song = item.queueEntry()?.song ?: continue
            // Each of these is work for the server and for YouTube, so not many are asked for that may never play.
            if (song.isVideo && index > player.currentMediaItemIndex + VIDEOS) continue
            // The first ones must still be here when the last one arrives.
            bytes += song.sizeBytes
            if (bytes > graph.streamRoom / 2 && index > first) return null
            wanted(item)?.let { return it }
        }
        return null
    }

    // One song that can't be had must not keep the ones after it waiting.
    private val failed = mutableMapOf<String, Long>()

    private fun wanted(item: MediaItem): Wanted? {
        val song = item.queueEntry()?.song ?: return null
        val key = item.localConfiguration?.customCacheKey ?: return null
        if (graph.downloads.copies.value.has(song) || graph.holds(key)) return null
        if (failed[key]?.let { SystemClock.elapsedRealtime() - it < AFTER_FAILURE_MS } == true) return null
        return Wanted(songUri(song.id), key)
    }

    companion object {
        private const val CHECK_MS = 250L
        private const val PAUSE_MS = 3_000L
        private const val AFTER_FAILURE_MS = 60_000L
        private const val ENOUGH_MS = 30_000L
        private const val SONGS = 12
        private const val VIDEOS = 4
        private const val SONGS_ON_MOBILE = 2

        /** Loads a whole song in one go where memory allows, instead of a few seconds at a time. */
        fun patientLoading(context: Context): DefaultLoadControl {
            val memory = context.getSystemService(ActivityManager::class.java).memoryClass * 1024 * 1024
            return DefaultLoadControl.Builder()
                .setBufferDurationsMs(60_000, 600_000, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
                .setTargetBufferBytes(minOf(memory / 6, 40 * 1024 * 1024))
                .build()
        }
    }
}
