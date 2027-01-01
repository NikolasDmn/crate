package crate.core

/**
 * Sets of songs that can be kept on the phone without being playlists. Each has a name that stands among
 * the kept playlists, so it is per account and backed up like them.
 */
object AutoKeep {
    const val FAVOURITES = "crate:favourites"
    const val NEWEST = "crate:newest"
    const val MOST_PLAYED = "crate:played"

    const val NEWEST_ALBUMS = 10
    const val TOP_SONGS = 100

    /** The songs of the sets that are switched on in [kept]. A favourite album counts with the favourite songs. */
    fun songs(library: Catalog, kept: Set<String>): List<Song> = buildList {
        if (FAVOURITES in kept) {
            addAll(library.songs.filter { it.favourite })
            library.albums.filter { it.favourite }.forEach { addAll(library.songsOf(it)) }
        }
        if (NEWEST in kept) library.albums.sortedByDescending { it.added }.take(NEWEST_ALBUMS).forEach { addAll(library.songsOf(it)) }
        if (MOST_PLAYED in kept) addAll(library.songs.filter { it.plays > 0 }.sortedByDescending { it.plays }.take(TOP_SONGS))
    }.distinctBy { it.id }
}
