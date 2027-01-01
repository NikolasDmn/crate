package crate.core

import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random

/** Songs picked from the library by how they were listened to. */
enum class Mix(val label: String) {
    FAVOURITES("Favourite songs"),
    MOST_PLAYED("Most played"),
    FORGOTTEN("Not heard lately"),
    UNHEARD("Never played"),
    EVERYTHING("Everything"),
    NEWEST("Newest songs"),
}

/** What the first page can show, best first in every row. A row that would look empty is left out by [Home.of]. */
data class Home(
    val mixes: Map<Mix, List<Song>> = emptyMap(),
    val played: List<Album> = emptyList(),
    val added: List<Album> = emptyList(),
    val forgotten: List<Album> = emptyList(),
    val unheard: List<Album> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val hearted: List<Album> = emptyList(),
    /** Albums that came out this year or last, newest year first. */
    val released: List<Album> = emptyList(),
    val heartedArtists: List<Artist> = emptyList(),
) {
    companion object {
        private const val DAY = 24 * 3600_000L
        private const val ROW = 14
        private const val MIX = 100
        const val FEWEST = 3

        private fun thisYear(now: Long) = Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).year

        /** [here] is false for songs that can't be played now. The picks with chance in them change once a day. */
        fun of(library: Catalog, now: Long, here: (Song) -> Boolean = { true }): Home {
            val songs = library.songs.filter(here)
            val chance = { Random(now / DAY) }
            val longAgo = now - 30 * DAY
            val heard = songs.filter { it.plays > 0 }
            val mixes = buildMap {
                put(Mix.FAVOURITES, songs.filter { it.favourite })
                put(Mix.MOST_PLAYED, heard.sortedWith(compareByDescending<Song> { it.plays }.thenByDescending { it.playedAt }).take(MIX))
                put(Mix.FORGOTTEN, heard.filter { it.playedAt in 1 until longAgo }.sortedByDescending { it.plays }.take(MIX * 2).shuffled(chance()).take(MIX))
                // Only worth telling apart once something was played.
                if (heard.isNotEmpty()) put(Mix.UNHEARD, songs.filter { it.plays == 0 }.shuffled(chance()).take(MIX))
                put(Mix.EVERYTHING, songs)
                put(Mix.NEWEST, songs.filter { it.added > 0 }.sortedByDescending { it.added }.take(MIX))
            }.filterValues { it.size >= FEWEST }

            class Listened(val album: Album, songs: List<Song>) {
                val plays = songs.sumOf { it.plays }
                val last = songs.maxOf { it.playedAt }
                val each = plays.toFloat() / songs.size
            }
            val byAlbum = songs.groupBy { it.albumId }
            val albums = library.albums.mapNotNull { album -> byAlbum[album.id]?.let { Listened(album, it) } }
            fun row(all: List<Listened>) = all.take(ROW).map { it.album }.takeIf { it.size >= FEWEST }.orEmpty()

            val byArtist = heard.groupBy { it.albumArtist.lowercase() }.mapValues { (_, mine) -> mine.sumOf { it.plays } }
            return Home(
                mixes = mixes,
                heartedArtists = library.artists.filter { it.name.lowercase() in library.favouriteArtists },
                released = albums.map { it.album }.filter { (it.year ?: 0) in thisYear(now) - 1..thisYear(now) }
                    .sortedWith(compareByDescending<Album> { it.year }.thenByDescending { it.added }).take(ROW)
                    .takeIf { it.size >= FEWEST }.orEmpty(),
                hearted = albums.filter { it.album.favourite }.map { it.album }.sortedBy { Catalog.sortName(it.name) },
                played = row(albums.filter { it.last > 0 }.sortedByDescending { it.last }),
                // The songs of a new library may still be on their way.
                added = if (library.songs.isEmpty()) library.albums.sortedByDescending { it.added }.take(ROW)
                else albums.sortedByDescending { it.album.added }.take(ROW).map { it.album },
                forgotten = row(albums.filter { it.last in 1 until longAgo }.sortedByDescending { it.each }.take(ROW * 3).shuffled(chance())),
                unheard = if (heard.isEmpty()) emptyList() else row(albums.filter { it.plays == 0 }.shuffled(chance())),
                artists = library.artists.filter { it.name.lowercase() in byArtist }.sortedByDescending { byArtist.getValue(it.name.lowercase()) }
                    .take(ROW).takeIf { it.size >= FEWEST }.orEmpty(),
            )
        }
    }
}
