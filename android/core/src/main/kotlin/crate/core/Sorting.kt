package crate.core

/** The orders the albums of a library can be listed in. */
enum class AlbumOrder(val label: String) {
    NAME("By name"), ARTIST("By artist"), NEWEST("Newest first"), YEAR("By release year"),
    MOST_PLAYED("Most played"), LAST_PLAYED("Last played"), LONGEST("Longest first"),
}

/** The same for its songs. */
enum class SongOrder(val label: String) {
    TITLE("By title"), ARTIST("By artist"), ALBUM("By album"), NEWEST("Newest first"), MOST_PLAYED("Most played"),
    LAST_PLAYED("Last played"), LONGEST("Longest first"),
}

/** The orders the playlists of a library can be listed in. None of them touches what is inside one. */
enum class ListOrder(val label: String) { NAME("By name"), PLAYED("Last played"), LONGEST("Most songs") }

enum class ArtistOrder(val label: String) { NAME("By name"), MOST_PLAYED("Most played"), MOST_ALBUMS("Most albums") }

/** Which albums the library shows. */
sealed interface AlbumFilter {
    val label: String
    /** [catalog] is read each time, so a filter stays right when the library changes under it. */
    fun keeps(album: Album, catalog: Catalog): Boolean

    data object All : AlbumFilter {
        override val label = "All albums"
        override fun keeps(album: Album, catalog: Catalog) = true
    }

    data object Hearted : AlbumFilter {
        override val label = "Favourites"
        override fun keeps(album: Album, catalog: Catalog) = album.favourite
    }

    data class Decade(val from: Int) : AlbumFilter {
        override val label = "${from}s"
        override fun keeps(album: Album, catalog: Catalog) = album.year?.let { it >= from && it < from + 10 } == true
    }

    data class Genre(val name: String) : AlbumFilter {
        override val label = name
        override fun keeps(album: Album, catalog: Catalog) = album.genre.equals(name, ignoreCase = true)
    }

    data object Unplayed : AlbumFilter {
        override val label = "Never played"
        override fun keeps(album: Album, catalog: Catalog) = catalog.songsOf(album).let { songs -> songs.isNotEmpty() && songs.all { it.plays == 0 } }
    }

    /** Whether every song is FLAC. An album whose formats aren't known is in neither. */
    data class Flac(val all: Boolean) : AlbumFilter {
        override val label = if (all) "In FLAC" else "Not all FLAC"
        override fun keeps(album: Album, catalog: Catalog): Boolean {
            val formats = catalog.songsOf(album).mapNotNull { it.format?.lowercase() }
            return formats.isNotEmpty() && formats.all { it == "flac" } == all
        }
    }
}

/** What there is to filter by: favourites if any, then the decades, newest first, then the genres. */
fun Catalog.albumFilters(): List<AlbumFilter> = buildList {
    add(AlbumFilter.All)
    if (albums.any { it.favourite }) add(AlbumFilter.Hearted)
    // Each of these only where it would leave some albums out and keep others.
    listOf(AlbumFilter.Unplayed, AlbumFilter.Flac(true), AlbumFilter.Flac(false)).forEach { filter ->
        if (albums.count { filter.keeps(it, this@albumFilters) } in 1 until albums.size) add(filter)
    }
    albums.mapNotNull { album -> album.year?.takeIf { it > 0 }?.let { it / 10 * 10 } }.distinct().sortedDescending()
        .forEach { add(AlbumFilter.Decade(it)) }
    genres.forEach { add(AlbumFilter.Genre(it.name)) }
}

/** [played] holds when each playlist was last started, by its id: a later one has a higher number. */
fun Catalog.playlists(order: ListOrder, played: Map<String, Int>): List<Playlist> = when (order) {
    ListOrder.NAME -> playlists
    ListOrder.PLAYED -> playlists.sortedByDescending { played[it.id] ?: 0 }
    ListOrder.LONGEST -> playlists.sortedByDescending { it.songIds.size }
}

fun Catalog.artists(order: ArtistOrder): List<Artist> = when (order) {
    ArtistOrder.NAME -> artists
    ArtistOrder.MOST_PLAYED -> {
        val plays = songs.groupBy { it.albumArtist.lowercase() }.mapValues { (_, mine) -> mine.sumOf { it.plays } }
        artists.sortedByDescending { plays[it.name.lowercase()] ?: 0 }
    }
    ArtistOrder.MOST_ALBUMS -> artists.sortedByDescending { it.albums.size }
}

/** Albums with the same place in an order, such as the ones never played, follow each other by name. */
fun Catalog.albums(order: AlbumOrder): List<Album> {
    val named = albums.sortedBy { Catalog.sortName(it.name) }
    // Sorting keeps the order of equals, so the list by name is the starting point for every other one.
    return when (order) {
        AlbumOrder.NAME -> named
        // Each name is worked out once, not at every comparison.
        AlbumOrder.ARTIST -> albums.map { Catalog.sortName(it.artist) to it }.sortedWith(compareBy({ it.first }, { it.second.year ?: 0 }))
            .map { it.second }
        AlbumOrder.NEWEST -> named.sortedByDescending { it.added }
        AlbumOrder.YEAR -> named.sortedByDescending { it.year ?: 0 }
        AlbumOrder.MOST_PLAYED -> {
            val plays = albums.associate { album -> album.id to songsOf(album).sumOf { it.plays } }
            named.sortedByDescending { plays.getValue(it.id) }
        }
        AlbumOrder.LAST_PLAYED -> {
            val at = albums.associate { album -> album.id to (songsOf(album).maxOfOrNull { it.playedAt } ?: 0L) }
            named.sortedByDescending { at.getValue(it.id) }
        }
        AlbumOrder.LONGEST -> {
            val length = albums.associate { album -> album.id to songsOf(album).sumOf { it.durationMs } }
            named.sortedByDescending { length.getValue(it.id) }
        }
    }
}

fun Catalog.songs(order: SongOrder): List<Song> = songs.ordered(order)

fun List<Song>.ordered(order: SongOrder): List<Song> {
    val songs = this
    val titled = songs.map { Catalog.sortName(it.title) to it }.sortedBy { it.first }.map { it.second }
    return when (order) {
        SongOrder.TITLE -> titled
        // An artist's songs come album by album, as they were meant to run.
        SongOrder.ARTIST -> songs.map { Triple(Catalog.sortName(it.artist), Catalog.sortName(it.album), it) }
            .sortedWith(compareBy({ it.first }, { it.second }, { it.third.disc }, { it.third.track })).map { it.third }
        SongOrder.ALBUM -> songs.map { Catalog.sortName(it.album) to it }
            .sortedWith(compareBy({ it.first }, { it.second.albumId }, { it.second.disc }, { it.second.track })).map { it.second }
        SongOrder.LONGEST -> titled.sortedByDescending { it.durationMs }
        SongOrder.NEWEST -> titled.sortedByDescending { it.added }
        SongOrder.MOST_PLAYED -> titled.sortedByDescending { it.plays }
        SongOrder.LAST_PLAYED -> titled.sortedByDescending { it.playedAt }
    }
}
