package crate.app.play

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import crate.app.graph
import crate.core.Shuffle
import crate.app.R
import crate.app.data.CoverProvider
import crate.app.data.Recent
import crate.core.Album
import crate.core.Catalog
import crate.core.Playlist
import crate.core.Song

/**
 * The library as Android Auto and other system players browse it: four short lists, two taps to any song.
 *
 * A list is named "album/ID", "playlist/ID" or by its kind. A song in it is "LIST#INDEX", so that
 * choosing one plays the whole list from there. "LIST#shuffle" plays the list shuffled.
 */
class CarLibrary(private val context: Context, private val catalog: Catalog, private val recent: List<Recent>) {
    /** Songs to play, and where to start. */
    data class Pick(val songs: List<Song>, val start: Int, val from: String, val shuffle: Boolean, val recent: Recent? = null)

    fun root(): MediaItem = folder(ROOT, "crate", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)

    fun item(id: String): MediaItem? = when {
        id == ROOT -> root()
        '#' in id -> children(id.substringBeforeLast('#')).firstOrNull { it.mediaId == id }
        id.startsWith(ALBUM) -> catalog.album(id.removePrefix(ALBUM))?.let(::album)
        id.startsWith(PLAYLIST) -> playlistOf(id)?.let(::playlist)
        else -> children(ROOT).firstOrNull { it.mediaId == id }
    }

    fun children(id: String): List<MediaItem> = when (id) {
        ROOT -> listOf(
            folder(RECENT, "Jump back in", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, R.drawable.ic_home, grid = true),
            folder(PLAYLISTS, "Playlists", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, R.drawable.ic_queue),
            folder(ALBUMS, "Albums", MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS, R.drawable.ic_album, grid = true),
            folder(FAVOURITES, "Favourites", MediaMetadata.MEDIA_TYPE_PLAYLIST, R.drawable.ic_heart),
        )
        RECENT -> recent.mapNotNull { what ->
            when (what.kind) {
                Recent.Kind.ALBUM -> catalog.album(what.id)?.let(::album)
                Recent.Kind.PLAYLIST -> playlistOf(PLAYLIST + what.id)?.let(::playlist)
            }
        }.ifEmpty { catalog.albums.sortedByDescending { it.added }.take(12).map(::album) }
        PLAYLISTS -> catalog.playlists.filter { it.songIds.isNotEmpty() }.map(::playlist)
        ALBUMS -> catalog.albums.sortedBy { Catalog.sortName(it.name) }.map(::album)
        else -> songs(id).let { songs ->
            val shuffle = playable("$id#$SHUFFLE", "Shuffle", null, null).takeIf { songs.size > 1 && !id.startsWith(ALBUM) }
            listOfNotNull(shuffle) + songs.mapIndexed { i, song -> playable("$id#$i", song.title, song.artist, song.coverId) }
        }
    }

    fun search(typed: String): List<MediaItem> {
        val found = catalog.search(typed, 12)
        return found.playlists.map(::playlist) + found.albums.map(::album) +
            found.songs.map { playable("$SONG${it.id}#0", it.title, it.artist, it.coverId) }
    }

    /** What choosing this item should play. */
    fun pick(id: String): Pick? {
        val list = id.substringBeforeLast('#')
        val songs = songs(list).ifEmpty { return null }
        val at = id.substringAfterLast('#', "0")
        val from = when {
            list.startsWith(PLAYLIST) -> playlistOf(list)?.name.orEmpty()
            list == FAVOURITES -> "Favourites"
            else -> songs.first().album
        }
        val recent = when {
            list.startsWith(PLAYLIST) -> Recent(Recent.Kind.PLAYLIST, list.removePrefix(PLAYLIST))
            list.startsWith(ALBUM) -> Recent(Recent.Kind.ALBUM, list.removePrefix(ALBUM))
            else -> null
        }
        return Pick(songs, (at.toIntOrNull() ?: 0).coerceIn(songs.indices), from, at == SHUFFLE, recent)
    }

    /** What to play for a spoken request. Nothing in particular means a shuffle of everything. */
    fun asked(words: String): Pick? {
        if (words.isBlank()) return Pick(Shuffle.without(catalog.songs, context.graph.settings.choices.value.skipped).shuffled().take(500), 0, "", true).takeIf { it.songs.isNotEmpty() }
        val found = catalog.search(words, 1)
        val artist = found.artists.firstOrNull()
        val said = Catalog.plain(words)
        val song = found.songs.firstOrNull()
        return when {
            found.playlists.isNotEmpty() -> pick(PLAYLIST + found.playlists.first().id)
            artist != null -> Pick(artist.albums.flatMap(catalog::songsOf), 0, artist.name, true).takeIf { it.songs.isNotEmpty() }
            found.albums.isNotEmpty() && (song == null || Catalog.plain(song.title) != said) -> pick(ALBUM + found.albums.first().id)
            song != null -> Pick(listOf(song), 0, song.album, false)
            else -> null
        }
    }

    private fun songs(list: String): List<Song> = when {
        list == FAVOURITES -> catalog.songs.filter { it.favourite }
        list.startsWith(ALBUM) -> catalog.album(list.removePrefix(ALBUM))?.let(catalog::songsOf).orEmpty()
        list.startsWith(PLAYLIST) -> playlistOf(list)?.let(catalog::songsOf).orEmpty()
        list.startsWith(SONG) -> listOfNotNull(catalog.song(list.removePrefix(SONG)))
        else -> emptyList()
    }

    private fun playlistOf(id: String): Playlist? = catalog.playlists.firstOrNull { it.id == id.removePrefix(PLAYLIST) }

    private fun album(album: Album) = item(
        ALBUM + album.id, album.name, album.artist, CoverProvider.address(context, album.coverId), MediaMetadata.MEDIA_TYPE_ALBUM, folder = true,
    )

    private fun playlist(list: Playlist) = item(
        PLAYLIST + list.id, list.name, if (list.songIds.size == 1) "1 song" else "${list.songIds.size} songs",
        CoverProvider.address(context, catalog.songsOf(list).firstOrNull { it.coverId != null }?.coverId),
        MediaMetadata.MEDIA_TYPE_PLAYLIST, folder = true,
    )

    private fun playable(id: String, title: String, subtitle: String?, coverId: String?) =
        item(id, title, subtitle, CoverProvider.address(context, coverId), MediaMetadata.MEDIA_TYPE_MUSIC, folder = false)

    private fun folder(id: String, title: String, type: Int, icon: Int? = null, grid: Boolean = false) = item(
        id, title, null, icon?.let { Uri.parse("android.resource://${context.packageName}/$it") }, type, folder = true, grid = grid,
    )

    private fun item(id: String, title: String, subtitle: String?, cover: Uri?, type: Int, folder: Boolean, grid: Boolean = false): MediaItem =
        MediaItem.Builder().setMediaId(id).setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setArtist(subtitle).setSubtitle(subtitle).setArtworkUri(cover)
                .setMediaType(type).setIsBrowsable(folder).setIsPlayable(!folder)
                .setExtras(Bundle().apply {
                    if (grid) putInt(
                        MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
                    )
                })
                .build(),
        ).build()

    companion object {
        const val ROOT = "root"
        private const val RECENT = "recent"
        private const val PLAYLISTS = "playlists"
        private const val ALBUMS = "albums"
        private const val FAVOURITES = "favourites"
        private const val ALBUM = "album/"
        private const val PLAYLIST = "playlist/"
        private const val SONG = "song/"
        val LISTS = listOf(RECENT, PLAYLISTS, ALBUMS, FAVOURITES)
        private const val SHUFFLE = "shuffle"
    }
}
