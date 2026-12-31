package crate.app.play

import android.content.Context
import android.net.Uri
import android.util.LruCache
import androidx.media3.cast.Cast
import androidx.media3.cast.DefaultCastOptionsProvider
import androidx.media3.cast.DefaultMediaItemConverter
import androidx.media3.cast.MediaItemConverter
import androidx.media3.common.MediaItem
import androidx.mediarouter.media.MediaRouteSelector
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaQueueItem
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import crate.app.Graph
import crate.core.Song
import crate.core.isVideo

/** What the speaker plays by itself. The rest is converted to MP3 by the music server. */
private val PLAYABLE = mapOf(
    "flac" to "audio/flac", "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "mp4" to "audio/mp4", "aac" to "audio/aac",
    "ogg" to "audio/ogg", "oga" to "audio/ogg", "opus" to "audio/ogg", "wav" to "audio/wav",
)

/**
 * Turns songs into something a Chromecast can fetch by itself.
 *
 * These addresses hold the account's sign-in, because a speaker can't send it any other way. They are made
 * only here, for the speaker that was picked, and the app goes on using its own crate:// addresses.
 */
class CastItems(private val graph: Graph) : MediaItemConverter {
    private val plain = DefaultMediaItemConverter()
    private val sent = LruCache<String, MediaItem>(2_000)

    override fun toMediaQueueItem(mediaItem: MediaItem): MediaQueueItem {
        val entry = mediaItem.queueEntry()
        val server = graph.server
        if (entry == null || server == null) return plain.toMediaQueueItem(mediaItem)
        sent.put(entry.entry, mediaItem)
        val video = entry.song.isVideo
        val crate = graph.crate.server.value
        if (video && crate == null) return plain.toMediaQueueItem(mediaItem)
        val type = if (video) "audio/mp4" else PLAYABLE[entry.song.format?.lowercase()]
        return plain.toMediaQueueItem(
            mediaItem.buildUpon()
                .setMediaId(entry.entry)
                .setUri(
                    if (video) crate!!.speakerUrl(entry.song.id).toString()
                    else server.castUrl(entry.song.id, convert = type == null).toString(),
                )
                .setMimeType(type ?: "audio/mpeg")
                .setMediaMetadata(
                    mediaItem.mediaMetadata.buildUpon()
                        // A song from YouTube carries its cover's own address.
                        .setArtworkUri(entry.song.coverId?.let { Uri.parse(if (video) it else server.coverUrl(it).toString()) }).build(),
                )
                .build(),
        )
    }

    /** The app's own item again, so the queue, the menus and the play counts work as always. */
    override fun toMediaItem(mediaQueueItem: MediaQueueItem): MediaItem =
        mediaQueueItem.media?.contentId?.let { sent[it] } ?: plain.toMediaItem(mediaQueueItem)
}

object Casting {
    /** Casting needs Google Play services on the phone. */
    fun isPossible(context: Context) =
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

    val selector: MediaRouteSelector by lazy {
        MediaRouteSelector.Builder()
            .addControlCategory(CastMediaControlIntent.categoryForCast(DefaultCastOptionsProvider.APP_ID_DEFAULT_RECEIVER_WITH_DRM)).build()
    }

    /** Main thread. Calling it again does nothing. */
    fun start(context: Context) = Cast.getSingletonInstance(context).initialize()

    fun stop(context: Context) = Cast.getSingletonInstance(context).endCurrentSession(true)

    /** Songs from YouTube need a crate server that knows how to make a link for a speaker: [videos]. */
    fun canPlay(song: Song, videos: Boolean) = videos || !song.isVideo

    fun canPlay(item: MediaItem, videos: Boolean) = item.queueEntry()?.song?.let { canPlay(it, videos) } == true
}

/**
 * The queue while it plays on a speaker. A speaker refuses a long one, so it gets the part around the
 * playing song, and more as it goes on. This remembers the parts it does not have.
 */
class CastWindow {
    var before = emptyList<MediaItem>()
        private set
    var rest = emptyList<MediaItem>()
        private set

    data class Part(val items: List<MediaItem>, val index: Int)

    /** The part to send at first. */
    fun open(items: List<MediaItem>, index: Int): Part {
        val from = (index - BEFORE).coerceAtLeast(0)
        val to = (index + AFTER).coerceAtMost(items.size)
        before = items.subList(0, from).toList()
        rest = items.subList(to, items.size).toList()
        return Part(items.subList(from, to).toList(), index - from)
    }

    /** Songs to send now, once only [left] are still to come on the speaker. */
    fun more(left: Int): List<MediaItem> {
        if (left >= LOW || rest.isEmpty()) return emptyList()
        return rest.take(STEP).also { rest = rest.drop(STEP) }
    }

    /** Songs added by hand: what fits goes to the speaker, what does not waits. */
    fun fit(items: List<MediaItem>): List<MediaItem> {
        if (items.size > STEP) rest = items.drop(STEP) + rest
        return items.take(STEP)
    }

    /** The whole queue again. */
    fun close(items: List<MediaItem>, index: Int): Part =
        Part(before + items + rest, before.size + index).also { clear() }

    fun clear() {
        before = emptyList()
        rest = emptyList()
    }

    private companion object {
        const val BEFORE = 5
        const val AFTER = 35
        const val STEP = 20
        const val LOW = 15
    }
}
