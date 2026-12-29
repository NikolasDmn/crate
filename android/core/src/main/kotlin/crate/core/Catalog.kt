package crate.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** The phone's copy of a library: everything browsing and search need, without a connection. */
@Serializable
data class Catalog(
    val albums: List<Album> = emptyList(),
    val songs: List<Song> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    /** When every song was last read from the server. */
    val songsReadAt: Long = 0,
    /** False for a library saved before play counts were read. */
    val playsRead: Boolean = false,
) {
    @Transient
    private val byId = lazy { songs.associateBy { it.id } }

    @Transient
    private val byAlbum = lazy {
        songs.groupBy { it.albumId }.mapValues { (_, songs) -> songs.sortedWith(compareBy({ it.disc }, { it.track }, { it.title })) }
    }

    @Transient
    private val artistList = lazy {
        albums.groupBy { it.artist.lowercase() }.values
            .map { mine -> Artist(mine.first().artist, mine.sortedByDescending { it.year ?: 0 }) }
            .sortedBy { sortName(it.name) }
    }

    @Transient
    private val genreList = lazy {
        albums.filter { it.genre != null }.groupBy { it.genre!!.lowercase() }.values
            .map { mine -> Genre(mine.first().genre!!, mine) }.sortedBy { it.name.lowercase() }
    }

    val artists: List<Artist> get() = artistList.value
    val genres: List<Genre> get() = genreList.value

    fun song(id: String): Song? = byId.value[id]
    fun album(id: String): Album? = albums.firstOrNull { it.id == id }
    fun songsOf(album: Album): List<Song> = byAlbum.value[album.id].orEmpty()
    fun songsOf(playlist: Playlist): List<Song> = playlist.songIds.mapNotNull { byId.value[it] }

    fun search(typed: String, limit: Int = 30): Found {
        val words = plain(typed).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return Found()
        return Found(
            songs = best(songIndex.value, words, limit),
            albums = best(albumIndex.value, words, limit),
            artists = best(artists.map { Entry(it, plain(it.name), "") }, words, limit),
            playlists = best(playlists.map { Entry(it, plain(it.name), "") }, words, limit),
        )
    }

    private class Entry<T>(val item: T, val name: String, val about: String)

    @Transient
    private val songIndex = lazy { songs.map { Entry(it, plain(it.title), plain("${it.artist} ${it.album}")) } }

    @Transient
    private val albumIndex = lazy { albums.map { Entry(it, plain(it.name), plain(it.artist)) } }

    // Best first: the name starts with what was typed, then holds it, then the artist or album does.
    private fun <T> best(all: List<Entry<T>>, words: List<String>, limit: Int): List<T> = all.mapNotNull { entry ->
        when {
            !words.all { it in entry.name || it in entry.about } -> null
            entry.name.startsWith(words.joinToString(" ")) -> 0 to entry.item
            words.all { it in entry.name } -> 1 to entry.item
            else -> 2 to entry.item
        }
    }.sortedBy { it.first }.take(limit).map { it.second }

    companion object {
        private val marks = Regex("\\p{Mn}+")
        private val other = Regex("[^\\p{L}\\p{N}]+")

        /** Lower case, without accents or punctuation, so "sigur ros" finds "Sigur Rós". */
        fun plain(text: String): String =
            java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).replace(marks, "").replace("'", "").replace("’", "")
                .replace(other, " ").trim().lowercase()

        fun sortName(name: String) = plain(name).removePrefix("the ")
    }
}

data class Artist(val name: String, val albums: List<Album>)
data class Genre(val name: String, val albums: List<Album>)
data class Found(
    val songs: List<Song> = emptyList(),
    val albums: List<Album> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
) {
    val isEmpty get() = songs.isEmpty() && albums.isEmpty() && artists.isEmpty() && playlists.isEmpty()
}
