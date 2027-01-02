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
import crate.core.Artist
import crate.core.Genre
import crate.core.Catalog
import crate.core.Playlist
import crate.core.Song
import kotlin.math.abs

/**
 * The library as Android Auto and other system players browse it: four short lists, with other ways
 * into the albums (artists, genres, favourites, newest, most played) at the top of Albums.
 *
 * A list is named "album/ID", "playlist/ID" or by its kind. A song in it is "LIST#INDEX:SONG", so that
 * choosing one plays the whole list from there, also when the list has changed since it was shown. "LIST#shuffle" plays the list shuffled.
 */
class CarLibrary(private val context: Context, private val catalog: Catalog, private val recent: List<Recent>) {
    /** Songs to play, and where to start. */
    data class Pick(val songs: List<Song>, val start: Int, val from: String, val shuffle: Boolean, val recent: Recent? = null)

    fun root(): MediaItem = folder(ROOT, "crate", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)

    fun item(id: String): MediaItem? = when {
        id == ROOT -> root()
        id == SHUFFLE_ALL -> shuffleAll()
        // Names may hold a '#' of their own, so these are matched before positions in a list.
        id.startsWith(ARTIST) && !id.endsWith("#$SHUFFLE") -> artistOf(id)?.let(::artist)
        id.startsWith(GENRE) && !id.endsWith("#$SHUFFLE") -> genreOf(id)?.let(::genre)
        '#' in id -> children(id.substringBeforeLast('#')).firstOrNull { it.mediaId == id }
        id.startsWith(ALBUM) -> catalog.album(id.removePrefix(ALBUM))?.let(::album)
        id.startsWith(PLAYLIST) -> playlistOf(id)?.let(::playlist)
        else -> children(ROOT).firstOrNull { it.mediaId == id }
    }

    fun children(id: String): List<MediaItem> = when (id) {
        ROOT -> listOf(
            folder(RECENT, "Jump back in", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, R.drawable.ic_home, grid = true),
            folder(PLAYLISTS, "Playlists", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, R.drawable.ic_queue, grid = true),
            folder(ALBUMS, "Albums", MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS, R.drawable.ic_album, grid = true),
            folder(FAVOURITES, "Favourites", MediaMetadata.MEDIA_TYPE_PLAYLIST, R.drawable.ic_heart),
        )
        RECENT -> home()
        PLAYLISTS -> catalog.playlists.filter { it.songIds.isNotEmpty() }.map(::playlist)
        ALBUMS -> shortcuts().map { it.under("Browse") } +
            catalog.albums.sortedBy { Catalog.sortName(it.name) }.map { album(it).under("All albums") }
        ARTISTS -> catalog.artists.sortedBy { it.name.lowercase() !in catalog.favouriteArtists }.map(::artist)
        GENRES -> catalog.genres.map(::genre)
        HEARTED -> hearted().map(::album)
        ADDED -> catalog.albums.sortedByDescending { it.added }.take(FEW).map(::album)
        else -> if (id.startsWith(ARTIST) || id.startsWith(GENRE)) {
            val albums = albumsOf(id)
            listOfNotNull(playable("$id#$SHUFFLE", "Shuffle", null, null).takeIf { albums.isNotEmpty() }) + albums.map(::album)
        } else songs(id).let { songs ->
            val shuffle = playable("$id#$SHUFFLE", "Shuffle", null, null).takeIf { songs.size > 1 && !id.startsWith(ALBUM) }
            listOfNotNull(shuffle) + songs.mapIndexed { i, song -> playable("$id#$i:${song.id}", song.title, song.artist, song.coverId) }
        }
    }

    fun search(typed: String): List<MediaItem> {
        val found = catalog.search(typed, 12)
        return found.playlists.map { playlist(it).under("Playlists") } +
            found.artists.map { artist(it).under("Artists") } +
            found.albums.map { album(it).under("Albums") } +
            found.songs.map { playable("$SONG${it.id}#0", it.title, it.artist, it.coverId).under("Songs") }
    }

    /** The first page: one tap to have music on, then what was played lately and what is new. */
    private fun home(): List<MediaItem> {
        val played = recent.mapNotNull { what ->
            when (what.kind) {
                Recent.Kind.ALBUM -> catalog.album(what.id)?.let(::album)
                Recent.Kind.PLAYLIST -> playlistOf(PLAYLIST + what.id)?.let(::playlist)
            }
        }
        val there = played.mapTo(mutableSetOf()) { it.mediaId }
        val new = catalog.albums.sortedByDescending { it.added }.take(NEWEST).map(::album).filter { it.mediaId !in there }
        return listOfNotNull(shuffleAll().takeIf { catalog.songs.isNotEmpty() }) +
            played.map { it.under("Jump back in") } + new.map { it.under("Recently added") }
    }

    private fun shuffleAll() = playable(SHUFFLE_ALL, "Shuffle all", null, null)

    /** A heading above this item and the others next to it that have the same one. */
    private fun MediaItem.under(title: String): MediaItem {
        val extras = Bundle(mediaMetadata.extras ?: Bundle.EMPTY)
        extras.putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, title)
        return buildUpon().setMediaMetadata(mediaMetadata.buildUpon().setExtras(extras).build()).build()
    }

    /** The other ways into the albums, shown above them. Only those with something in them. */
    private fun shortcuts(): List<MediaItem> = listOfNotNull(
        folder(ARTISTS, "Artists", MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS, grid = true).takeIf { catalog.artists.isNotEmpty() },
        folder(GENRES, "Genres", MediaMetadata.MEDIA_TYPE_FOLDER_GENRES).takeIf { catalog.genres.isNotEmpty() },
        folder(HEARTED, "Favourite albums", MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS, grid = true).takeIf { hearted().isNotEmpty() },
        folder(ADDED, "Recently added", MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS, grid = true).takeIf { catalog.albums.isNotEmpty() },
        folder(MOST, "Most played", MediaMetadata.MEDIA_TYPE_PLAYLIST).takeIf { catalog.songs.any { it.plays > 0 } },
    )

    private fun hearted() = catalog.albums.filter { it.favourite }.sortedBy { Catalog.sortName(it.name) }

    private fun artistOf(id: String) = catalog.artists.firstOrNull { it.name.equals(id.removePrefix(ARTIST), ignoreCase = true) }

    private fun genreOf(id: String) = catalog.genres.firstOrNull { it.name.equals(id.removePrefix(GENRE), ignoreCase = true) }

    private fun albumsOf(id: String): List<Album> =
        (if (id.startsWith(ARTIST)) artistOf(id)?.albums else genreOf(id)?.albums).orEmpty()

    /** What choosing this item should play. */
    fun pick(id: String): Pick? {
        if (id == SHUFFLE_ALL) return asked("")
        val place = id.substringAfterLast('#', "").takeIf { it == SHUFFLE || it.substringBefore(':').toIntOrNull() != null }
        val list = if (place == null) id else id.substringBeforeLast('#')
        val songs = songs(list).ifEmpty { return null }
        val at = place ?: "0"
        val from = when {
            list.startsWith(PLAYLIST) -> playlistOf(list)?.name.orEmpty()
            list == FAVOURITES -> "Favourites"
            list == MOST -> "Most played"
            list.startsWith(ARTIST) -> artistOf(list)?.name.orEmpty()
            list.startsWith(GENRE) -> genreOf(list)?.name.orEmpty()
            else -> songs.first().album
        }
        val recent = when {
            list.startsWith(PLAYLIST) -> Recent(Recent.Kind.PLAYLIST, list.removePrefix(PLAYLIST))
            list.startsWith(ALBUM) -> Recent(Recent.Kind.ALBUM, list.removePrefix(ALBUM))
            else -> null
        }
        // A tunnel or a sync in between leaves other songs in front of the chosen one. A playlist can hold it twice.
        val index = at.substringBefore(':').toIntOrNull() ?: 0
        val chosen = at.substringAfter(':', "")
        val start = songs.indices.filter { songs[it].id == chosen }.minByOrNull { abs(it - index) } ?: index.coerceIn(songs.indices)
        return Pick(songs, start, from, at == SHUFFLE, recent)
    }

    /** What to play for a spoken request. Nothing in particular means a shuffle of everything. */
    fun asked(words: String): Pick? {
        if (words.isBlank()) return Pick(Shuffle.without(catalog.songs, context.graph.settings.choices.value.skipped).shuffled().take(500), 0, "", true).takeIf { it.songs.isNotEmpty() }
        val found = catalog.search(words, 1)
        val artist = found.artists.firstOrNull()
        val said = Catalog.plain(words)
        val song = found.songs.firstOrNull()
        val genre = catalog.genres.firstOrNull { Catalog.plain(it.name) == said }
        return when {
            said in FAVOURITE_WORDS -> pick("$FAVOURITES#$SHUFFLE")
            found.playlists.isNotEmpty() -> pick(PLAYLIST + found.playlists.first().id)
            genre != null && (song == null || Catalog.plain(song.title) != said) -> pick("$GENRE${genre.name}#$SHUFFLE")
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
        list == MOST -> catalog.songs.filter { it.plays > 0 }.sortedByDescending { it.plays }.take(FEW)
        list.startsWith(ARTIST) || list.startsWith(GENRE) -> albumsOf(list).flatMap(catalog::songsOf)
        list.startsWith(SONG) -> listOfNotNull(catalog.song(list.removePrefix(SONG)))
        else -> emptyList()
    }

    private fun playlistOf(id: String): Playlist? = catalog.playlists.firstOrNull { it.id == id.removePrefix(PLAYLIST) }

    private fun album(album: Album) = item(
        ALBUM + album.id, album.name, album.artist, CoverProvider.address(context, album.coverId), MediaMetadata.MEDIA_TYPE_ALBUM, folder = true,
    )

    private fun artist(artist: Artist) = item(
        ARTIST + artist.name, artist.name, if (artist.albums.size == 1) "1 album" else "${artist.albums.size} albums",
        CoverProvider.address(context, artist.albums.firstOrNull { it.coverId != null }?.coverId),
        MediaMetadata.MEDIA_TYPE_ARTIST, folder = true,
    )

    private fun genre(genre: Genre) = item(
        GENRE + genre.name, genre.name, if (genre.albums.size == 1) "1 album" else "${genre.albums.size} albums",
        CoverProvider.address(context, genre.albums.firstOrNull { it.coverId != null }?.coverId),
        MediaMetadata.MEDIA_TYPE_GENRE, folder = true,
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
        private const val ARTISTS = "artists"
        private const val GENRES = "genres"
        private const val HEARTED = "hearted"
        private const val ADDED = "added"
        private const val MOST = "most"
        private const val ARTIST = "artist/"
        private const val GENRE = "genre/"
        private const val FEW = 50
        private const val NEWEST = 12
        private const val SHUFFLE_ALL = "all#shuffle"
        private val FAVOURITE_WORDS = setOf("favourites", "favorites", "my favourites", "my favorites", "my favourite songs", "my favorite songs")
        private const val ALBUM = "album/"
        private const val PLAYLIST = "playlist/"
        private const val SONG = "song/"
        val LISTS = listOf(RECENT, PLAYLISTS, ALBUMS, FAVOURITES, ARTISTS, GENRES, HEARTED, ADDED, MOST)
        private const val SHUFFLE = "shuffle"
    }
}
