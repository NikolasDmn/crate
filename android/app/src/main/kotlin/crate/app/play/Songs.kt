package crate.app.play

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import crate.core.Album
import crate.core.Song

// Players, notifications and other apps only ever see these addresses.
fun songUri(songId: String): Uri = Uri.Builder().scheme("crate").authority("song").appendPath(songId).build()
fun coverUri(coverId: String): Uri = Uri.Builder().scheme("crate").authority("cover").appendPath(coverId).build()

private const val ALBUM_ID = "crate.albumId"
private const val ALBUM_ARTIST = "crate.albumArtist"
private const val COVER_ID = "crate.coverId"

fun Song.toMediaItem(cacheKey: String): MediaItem = MediaItem.Builder()
    .setMediaId(id)
    .setUri(songUri(id))
    .setCustomCacheKey(cacheKey)
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title).setArtist(artist).setAlbumTitle(album).setAlbumArtist(albumArtist)
            .setTrackNumber(track).setDiscNumber(disc).setDurationMs(durationMs)
            .setArtworkUri(coverId?.let { coverUri(it) })
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).setIsPlayable(true).setIsBrowsable(false)
            .setExtras(Bundle().apply {
                putString(ALBUM_ID, albumId)
                putString(ALBUM_ARTIST, albumArtist)
                putString(COVER_ID, coverId)
            })
            .build(),
    )
    .build()

val MediaMetadata.coverId: String? get() = extras?.getString(COVER_ID)

val MediaMetadata.crateAlbum: Album?
    get() = extras?.getString(ALBUM_ID)?.let {
        Album(it, albumTitle?.toString().orEmpty(), extras?.getString(ALBUM_ARTIST).orEmpty(), coverId = coverId)
    }
