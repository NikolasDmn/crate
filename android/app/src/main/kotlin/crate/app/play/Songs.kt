package crate.app.play

import android.net.Uri
import android.os.Bundle
import android.util.LruCache
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import crate.core.Song
import kotlinx.serialization.json.Json
import java.util.UUID

// Players, notifications and other apps only ever see these addresses.
fun songUri(songId: String): Uri = Uri.Builder().scheme("crate").authority("song").appendPath(songId).build()
fun coverUri(coverId: String): Uri = Uri.Builder().scheme("crate").authority("cover").appendPath(coverId).build()

private const val SONG = "crate.song"
private const val ENTRY = "crate.entry"
private const val PLACE = "crate.place"
private const val FROM = "crate.from"
private const val ADDED = "crate.added"
private val json = Json { ignoreUnknownKeys = true }

/** One place in the queue. The same song can be in it more than once. */
data class QueueEntry(
    val song: Song,
    /** Tells two entries with the same song apart. */
    val entry: String,
    /** Its place before shuffling. */
    val place: Double,
    /** The album or playlist it came from. */
    val from: String,
    /** True when it was added to the queue by hand. */
    val added: Boolean,
) {
    val byGuest get() = added && from == PlayQueue.GUESTS
}

fun Song.toMediaItem(
    place: Double = 0.0,
    from: String = album,
    added: Boolean = false,
    entry: String = UUID.randomUUID().toString(),
): MediaItem = MediaItem.Builder()
    .setMediaId(id)
    .setUri(songUri(id))
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title).setArtist(artist).setAlbumTitle(album).setAlbumArtist(albumArtist)
            .setTrackNumber(track).setDiscNumber(disc).setDurationMs(durationMs)
            .setArtworkUri(coverId?.let { coverUri(it) })
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).setIsPlayable(true).setIsBrowsable(false)
            .setExtras(Bundle().apply {
                putString(SONG, json.encodeToString(this@toMediaItem))
                putString(ENTRY, entry)
                putDouble(PLACE, place)
                putString(FROM, from)
                putBoolean(ADDED, added)
            })
            .build(),
    )
    .build()

// A queue is read again at every change. An entry never changes, so each is decoded once.
private val read = LruCache<String, QueueEntry>(10_000)

/** Null for an item that did not come from this app. */
fun MediaItem.queueEntry(): QueueEntry? {
    val extras = mediaMetadata.extras ?: return null
    val entry = extras.getString(ENTRY) ?: return null
    read[entry]?.let { return it }
    val song = extras.getString(SONG)?.let { runCatching { json.decodeFromString<Song>(it) }.getOrNull() } ?: return null
    return QueueEntry(song, entry, extras.getDouble(PLACE), extras.getString(FROM).orEmpty(), extras.getBoolean(ADDED))
        .also { read.put(entry, it) }
}
