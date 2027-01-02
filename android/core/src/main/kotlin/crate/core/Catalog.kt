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
    /** Names of the artists with a heart, in lower case. */
    val favouriteArtists: Set<String> = emptySet(),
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
            artists = best(artists.map { entry(it, it.name) }, words, limit),
            playlists = best(playlists.map { entry(it, it.name) }, words, limit),
        )
    }

    /**
     * The same library, with each name in memory once. A server repeats the artist, album and cover in every song of
     * an album, and read as they come, they take more room than everything else together.
     */
    internal fun shared(): Catalog {
        val seen = HashMap<String, String>()
        fun one(text: String) = seen.getOrPut(text) { text }
        return copy(
            albums = albums.map { it.copy(id = one(it.id), name = one(it.name), artist = one(it.artist), coverId = it.coverId?.let(::one), genre = it.genre?.let(::one)) },
            songs = songs.map {
                it.copy(
                    id = one(it.id), artist = one(it.artist), albumId = one(it.albumId), album = one(it.album), albumArtist = one(it.albumArtist),
                    coverId = it.coverId?.let(::one), format = it.format?.let(::one), genre = it.genre?.let(::one),
                )
            },
            playlists = playlists.map { list -> list.copy(songIds = list.songIds.map(::one)) },
        )
    }

    private class Entry<T>(val item: T, val name: String, val about: String, val latin: String?)

    private fun <T> entry(item: T, name: String, about: String = ""): Entry<T> {
        val first = plain(name)
        val rest = plain(about)
        return Entry(item, first, rest, Spelling.latin("$first $rest"))
    }

    @Transient
    private val songIndex = lazy { songs.map { entry(it, it.title, "${it.artist} ${it.album}") } }

    @Transient
    private val albumIndex = lazy { albums.map { entry(it, it.name, it.artist) } }

    // Best first: the name starts with what was typed, then holds it, then the artist or album does, then
    // another spelling of them. Only when none of that finds anything is a slip of the finger forgiven.
    private fun <T> best(all: List<Entry<T>>, words: List<String>, limit: Int): List<T> {
        val typed = words.joinToString(" ")
        val loose = words.map(Spelling::loose)
        val found = all.mapNotNull { entry ->
            when {
                words.all { it in entry.name || it in entry.about } -> when {
                    entry.name.startsWith(typed) -> 0 to entry.item
                    words.all { it in entry.name } -> 1 to entry.item
                    else -> 2 to entry.item
                }
                entry.latin != null && Spelling.loose(entry.latin).let { other -> loose.all { it in other } } -> 3 to entry.item
                else -> null
            }
        }.ifEmpty {
            all.filter { entry ->
                val there = "${entry.name} ${entry.about}".split(' ')
                words.all { word ->
                    word in entry.name || word in entry.about ||
                        word.length >= 4 && there.any { Spelling.near(word, it) || Spelling.near(word, it.take(word.length)) }
                }
            }.map { 4 to it.item }
        }
        return found.sortedBy { it.first }.take(limit).map { it.second }
    }

    companion object {
        private val marks = Regex("\\p{Mn}+")
        private val voiced = Regex("[\\u3041-\\u30ff][\\u3099\\u309a]")
        private val other = Regex("[^\\p{L}\\p{N}]+")

        /** Lower case, without accents or punctuation, so "sigur ros" finds "Sigur Rós". */
        fun plain(text: String): String = plainAscii(text) ?: plainAny(text)

        // Most names are plain English, and a large library has hundreds of thousands to get through: one pass,
        // without the normalizer or a pattern. Null hands anything else to [plainAny], which gives the same answer.
        private fun plainAscii(text: String): String? {
            val out = StringBuilder(text.length)
            var gap = false
            for (c in text) {
                if (c.code >= 128) return null
                if (c.isLetterOrDigit()) {
                    if (gap && out.isNotEmpty()) out.append(' ')
                    gap = false
                    out.append(c.lowercaseChar())
                } else if (c != '\'') {
                    gap = true
                }
            }
            return out.toString()
        }

        internal fun plainAny(text: String): String =
            // In Japanese the two dots make another letter, "ga" and not "ka", so those stay.
            java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
                .replace(voiced) { java.text.Normalizer.normalize(it.value, java.text.Normalizer.Form.NFC) }.replace(marks, "").replace("'", "").replace("’", "")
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
